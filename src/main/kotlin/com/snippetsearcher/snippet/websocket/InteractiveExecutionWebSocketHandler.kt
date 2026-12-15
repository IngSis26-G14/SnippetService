package com.snippetsearcher.snippet.websocket

import com.snippetsearcher.snippet.client.PrintScriptInteractiveClient
import com.snippetsearcher.snippet.service.InteractiveExecutionGatewayService
import com.snippetsearcher.snippet.service.PreparedProgressiveTest
import com.snippetsearcher.snippet.service.ProgressiveTestExecutionService
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.dto.validation.ValidationError
import org.springframework.web.server.ResponseStatusException
import jakarta.annotation.PreDestroy
import org.apache.tomcat.websocket.Constants
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.databind.ObjectMapper
import java.net.http.WebSocket
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Component
@ConditionalOnProperty(name = ["app.execution.gateway.enabled"], havingValue = "true")
class InteractiveExecutionWebSocketHandler(
    private val gateway: InteractiveExecutionGatewayService,
    private val upstream: PrintScriptInteractiveClient,
    private val mapper: ObjectMapper,
    @Value("\${app.execution.gateway.max-connections:16}") private val maxConnections: Int,
    @Value("\${app.execution.gateway.max-connections-per-user:2}") private val maxPerUser: Int,
    @Value("\${app.execution.gateway.max-unauthenticated:4}") private val maxUnauthenticated: Int,
    @Value("\${app.execution.gateway.start-timeout-ms:10000}") private val startTimeoutMs: Long,
    @Value("\${app.execution.gateway.upstream-connect-timeout-ms:5000}") private val connectTimeoutMs: Long,
    @Value("\${app.execution.gateway.max-duration-ms:300000}") private val maxDurationMs: Long,
    private val progressive: ProgressiveTestExecutionService,
) : TextWebSocketHandler() {
    init {
        require(maxConnections in 1..256 && maxPerUser in 1..maxConnections)
        require(maxUnauthenticated in 1..maxConnections)
        require(startTimeoutMs in 100..300_000 && connectTimeoutMs in 100..30_000)
        require(maxDurationMs in 100..3_600_000)
    }

    private enum class Phase { WAITING, INITIALIZING, READY, CLOSING }

    // All mutable connection state and admission counters are protected by gate.
    // Neither gate nor any state transition holds a lock during network I/O.
    private class TestRun(val prepared: PreparedProgressiveTest) {
        val outputs = mutableListOf<String>()
        var nextInput = 0
        var lastRequestId = 0L
        var outputCharacters = 0L
        var startedAt = 0L
    }

    private class Connection(val socket: WebSocketSession) {
        var phase = Phase.WAITING
        var work = 0
        var user: String? = null
        var downstream: WebSocket? = null
        var handshake: CompletableFuture<WebSocket>? = null
        var deadline: ScheduledFuture<*>? = null
        var pendingRequestId: Long? = null
        var cancelRequested = false
        var testRun: TestRun? = null
        var tokenExpiry: Instant? = null
        var executionDeadlineNanos = 0L
        val browserWriteLock = Any()
        val downstreamWriteLock = Any()
    }

    private val gate = Any()
    private val connections = mutableMapOf<String, Connection>()
    private var accepting = true
    private var unauthenticated = 0
    private val users = mutableMapOf<String, Int>()

    private fun executor(name: String) = ThreadPoolExecutor(
        maxConnections, maxConnections, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(maxConnections),
    ) { task -> Thread(task, name).apply { isDaemon = true } }

    private val workers = executor("gateway-init")
    // At most one close task per admitted connection. Capacity is retained until it finishes.
    private val closers = executor("gateway-close")
    private val timers = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

    private fun isActive(c: Connection): Boolean = synchronized(gate) { c.phase != Phase.CLOSING }

    private inner class InitTask(val c: Connection, val token: String, val id: UUID, val testId: UUID?) : Runnable {
        private val finished = AtomicBoolean()
        override fun run() {
            try { initialize(c, token, id, testId) }
            catch (_: Exception) { fail(c, "Execution unavailable") }
            finally { discard() }
        }
        fun discard() { if (finished.compareAndSet(false, true)) finishWork(c) }
    }

    // No synchronous upstream send on a JDK WebSocket listener thread. Demand resumes
    // only after the stored input has been sent. Capacity remains held until work exits.
    private inner class AutoInputTask(
        val c: Connection, val socket: WebSocket, val requestId: Long, val value: String,
    ) : Runnable {
        private val finished = AtomicBoolean()
        override fun run() {
            try {
                sendDownstream(c, mapOf("type" to "INPUT", "requestId" to requestId, "value" to value))
                if (isActive(c)) socket.request(1)
            } catch (_: Exception) { fail(c, "Execution connection failed") }
            finally { discard() }
        }
        fun discard() { if (finished.compareAndSet(false, true)) finishWork(c) }
    }

    override fun afterConnectionEstablished(session: WebSocketSession) {
        session.textMessageSizeLimit = 16_384
        (session as? StandardWebSocketSession)?.nativeSession?.userProperties?.apply {
            put(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, 5_000L)
            put(Constants.SESSION_CLOSE_TIMEOUT_PROPERTY, 5_000L)
        }
        val c = Connection(session)
        val admitted = synchronized(gate) {
            if (!accepting || connections.size >= maxConnections || unauthenticated >= maxUnauthenticated) false
            else {
                connections[session.id] = c
                unauthenticated++
                try {
                    c.deadline = timers.schedule({
                        synchronized(gate) {
                            if (c.phase == Phase.WAITING || c.phase == Phase.INITIALIZING) {
                                closeLocked(c, event("TIMED_OUT", "Initialization timed out"))
                            }
                        }
                    }, startTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: RuntimeException) {
                    closeLocked(c, null)
                }
                true
            }
        }
        if (!admitted) runCatching { session.close(CloseStatus.SERVICE_OVERLOAD) }
    }

    override fun handleTextMessage(session: WebSocketSession, message: TextMessage) {
        val c = synchronized(gate) {
            connections[session.id]?.takeIf { it.phase != Phase.CLOSING }?.also { it.work++ }
        } ?: return
        try {
            if (message.payloadLength > 16_384) throw IllegalArgumentException()
            val node = mapper.readTree(message.payload)
            if (!node.isObject || !node.path("type").isTextual) throw IllegalArgumentException()
            when (node.path("type").asText()) {
                "START", "START_TEST" -> {
                    if (!node.path("accessToken").isTextual || !node.path("snippetId").isTextual)
                        throw IllegalArgumentException()
                    val token = node.path("accessToken").asText()
                    val id = UUID.fromString(node.path("snippetId").asText())
                    val testId = if (node.path("type").asText() == "START_TEST") {
                        require(node.path("testId").isTextual)
                        UUID.fromString(node.path("testId").asText())
                    } else null
                    if (token.isBlank() || token.length > 8_192) throw IllegalArgumentException()
                    synchronized(gate) {
                        if (c.phase != Phase.WAITING) throw IllegalArgumentException()
                        c.phase = Phase.INITIALIZING
                        c.work++
                        val task = InitTask(c, token, id, testId)
                        try { workers.execute(task) }
                        catch (_: RuntimeException) {
                            task.discard()
                            closeLocked(c, event("FAILED", "Execution unavailable"))
                        }
                    }
                }
                "INPUT" -> {
                    val request = node.path("requestId")
                    val requestId = if (request.isIntegralNumber) request.asText().toLongOrNull() else null
                    val value = node.path("value")
                    if (requestId == null || requestId <= 0 || !value.isTextual ||
                        value.asText().length > 4_096 || value.asText().any { it == '\n' || it == '\r' })
                        throw IllegalArgumentException()
                    synchronized(gate) {
                        if (c.phase != Phase.READY || c.cancelRequested || c.testRun != null || c.pendingRequestId != requestId)
                            throw IllegalArgumentException()
                        c.pendingRequestId = null
                    }
                    sendDownstream(c, mapOf("type" to "INPUT", "requestId" to requestId, "value" to value.asText()))
                }
                "CANCEL" -> {
                    synchronized(gate) {
                        if (c.phase != Phase.READY || c.cancelRequested) throw IllegalArgumentException()
                        c.cancelRequested = true
                        if (c.testRun != null) {
                            // Cancellation selects the terminal state before persistence can start.
                            // Aborting the internal socket also cancels its interpreter session.
                            closeLocked(c, event("CANCELLED", "Execution cancelled"))
                        }
                    }
                    sendDownstream(c, mapOf("type" to "CANCEL"))
                }
                else -> throw IllegalArgumentException()
            }
        } catch (_: Exception) { fail(c, "Invalid command") }
        finally { finishWork(c) }
    }

    private fun initialize(c: Connection, token: String, id: UUID, testId: UUID?) {
        if (!isActive(c)) return
        val connected = { isActive(c) && c.socket.isOpen }
        val prepared = testId?.let { progressive.prepare(token, id, it, connected) }
        val (jwt, source) = if (prepared == null) gateway.authorizeAndLoad(token, id, connected)
            else prepared.first to prepared.second.source
        val expiry = jwt.expiresAt ?: throw IllegalArgumentException()
        if (!expiry.isAfter(Instant.now())) { fail(c, "Authentication expired"); return }
        val admitted = synchronized(gate) {
            if (c.phase != Phase.INITIALIZING) false
            else if ((users[source.userId] ?: 0) >= maxPerUser) false
            else {
                users[source.userId] = (users[source.userId] ?: 0) + 1
                unauthenticated--
                c.user = source.userId
                c.testRun = prepared?.second?.let { TestRun(it) }
                c.tokenExpiry = expiry
                true
            }
        }
        if (!admitted) { fail(c, "Connection limit reached"); return }
        // The container can mark the session closed before dispatching its close callback.
        if (!connected()) return
        val future = upstream.connect(DownstreamListener(c))
        // Keep this completion callback even if cleanup wins before registration.
        future.whenComplete { socket, _ -> if (socket != null && !isActive(c)) socket.abort() }
        val registered = synchronized(gate) {
            if (c.phase != Phase.INITIALIZING) false
            else { c.handshake = future; true }
        }
        if (!registered) { future.cancel(true); return }
        val socket = future.get(connectTimeoutMs, TimeUnit.MILLISECONDS)
        val attached = synchronized(gate) {
            if (c.phase != Phase.INITIALIZING) false
            else { c.downstream = socket; c.handshake = null; true }
        }
        if (!attached) { socket.abort(); return }
        val start = mapper.writeValueAsString(mapOf(
            "type" to "START", "version" to source.version, "content" to source.content,
        ))
        synchronized(c.downstreamWriteLock) {
            if (!connected()) return
            if (!expiry.isAfter(Instant.now())) { fail(c, "Authentication expired"); return }
            socket.sendText(start, true).orTimeout(5, TimeUnit.SECONDS).get(6, TimeUnit.SECONDS)
        }
        val ready = synchronized(gate) {
            if (c.phase != Phase.INITIALIZING) false
            else {
                val remaining = Duration.between(Instant.now(), expiry).toMillis()
                if (remaining <= 0) {
                    closeLocked(c, event("TIMED_OUT", "Authentication expired"))
                    false
                } else {
                    c.deadline?.cancel(false)
                    val duration = minOf(maxDurationMs, remaining)
                    val now = System.nanoTime()
                    c.executionDeadlineNanos = now + TimeUnit.MILLISECONDS.toNanos(duration)
                    c.testRun?.startedAt = now
                    c.deadline = timers.schedule({
                        synchronized(gate) {
                            if (c.phase == Phase.READY) closeLocked(c, event("TIMED_OUT", "Execution timed out"))
                        }
                    }, duration, TimeUnit.MILLISECONDS)
                    c.phase = Phase.READY
                    true
                }
            }
        }
        // Do not request upstream messages until START has been sent and READY is committed.
        // This prevents an early INPUT_REQUIRED from reaching a browser that cannot yet reply.
        if (ready) socket.request(1) else socket.abort()
    }

    private fun sendDownstream(c: Connection, command: Map<String, Any>) {
        val payload = mapper.writeValueAsString(command)
        synchronized(c.downstreamWriteLock) {
            val socket = synchronized(gate) {
                if (c.phase != Phase.READY) null else c.downstream
            } ?: return
            socket.sendText(payload, true).orTimeout(5, TimeUnit.SECONDS).get(6, TimeUnit.SECONDS)
        }
    }

    private inner class DownstreamListener(private val c: Connection) : WebSocket.Listener {
        private val partial = StringBuilder()
        override fun onOpen(webSocket: WebSocket) {
            // JDK WebSocket demand is initially zero; initialize() starts it after READY.
            if (!isActive(c)) webSocket.abort()
        }
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            val registered = synchronized(gate) {
                if (c.phase != Phase.READY) false else { c.work++; true }
            }
            if (!registered) return null
            try {
                if (data.length > 1_048_576 - partial.length) throw IllegalArgumentException()
                partial.append(data)
                if (last) {
                    val payload = partial.toString(); partial.setLength(0)
                    val node = mapper.readTree(payload)
                    if (!node.isObject || !node.path("type").isTextual) throw IllegalArgumentException()
                    when (node.path("type").asText()) {
                        "OUTPUT" -> {
                            synchronized(gate) {
                                if (c.phase != Phase.READY) return null
                                c.testRun?.let { run ->
                                    require(node.path("text").isTextual)
                                    val text = node.path("text").asText()
                                    require(run.outputs.size < 1_000 && run.outputCharacters + text.length <= 100_000)
                                    run.outputs.add(text)
                                    run.outputCharacters += text.length
                                }
                            }
                            sendBrowser(c, payload)
                        }
                        "INPUT_REQUIRED" -> {
                            val request = node.path("requestId")
                            val id = if (request.isIntegralNumber) request.asText().toLongOrNull() else null
                            if (id == null || id <= 0) throw IllegalArgumentException()
                            val automatic = synchronized(gate) {
                                if (c.phase != Phase.READY) return null
                                val run = c.testRun
                                if (run != null) {
                                    require(id > run.lastRequestId)
                                    run.lastRequestId = id
                                    val value = run.prepared.test.input.getOrNull(run.nextInput)
                                    if (value == null) {
                                        selectTestResultLocked(c, run, false, listOf(
                                            ValidationError("The program requires additional input", null, null, "runtime"),
                                        ))
                                    } else if (value.length > 4_096 || value.any { it == '\n' || it == '\r' }) {
                                        // Never silently change a stored input to fit the wire protocol.
                                        closeLocked(c, event("FAILED", "Stored input cannot be streamed"))
                                    } else {
                                        run.nextInput++
                                        c.work++
                                        val task = AutoInputTask(c, webSocket, id, value)
                                        try { workers.execute(task) }
                                        catch (_: RuntimeException) {
                                            task.discard()
                                            closeLocked(c, event("FAILED", "Execution unavailable"))
                                        }
                                    }
                                    true
                                } else {
                                    if (c.pendingRequestId != null) throw IllegalArgumentException()
                                    c.pendingRequestId = id
                                    false
                                }
                            }
                            // The input task owns the next demand; never forward test prompts
                            // to the browser, and never request the next frame twice.
                            if (automatic) return null
                            sendBrowser(c, payload)
                        }
                        "COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT" -> {
                            val type = node.path("type").asText()
                            val run = synchronized(gate) { c.testRun }
                            if (run != null && type in setOf("COMPLETED", "FAILED")) {
                                val errorsNode = node.path("errors")
                                val errors: List<ValidationError> = if (errorsNode.isArray) {
                                    require(errorsNode.size() <= 100)

                                    (0 until errorsNode.size()).map { index ->
                                        mapper.readValue(
                                            errorsNode.get(index).toString(),
                                            ValidationError::class.java
                                        )
                                    }
                                } else {
                                    require(errorsNode.isMissingNode)
                                    emptyList()
                                }
                                synchronized(gate) {
                                    if (type == "COMPLETED") {
                                        require(errors.isEmpty())
                                        selectTestResultLocked(c, run, true, errors)
                                    } else if (errors.isNotEmpty()) {
                                        selectTestResultLocked(c, run, false, errors)
                                    } else {
                                        // A generic engine/transport/resource failure is not a completed test.
                                        closeLocked(c, payload)
                                    }
                                }
                            } else synchronized(gate) { closeLocked(c, payload) }
                        }
                        else -> throw IllegalArgumentException()
                    }
                }
                if (isActive(c)) webSocket.request(1)
            } catch (_: Exception) { fail(c, "Downstream protocol error") }
            finally { finishWork(c) }
            return null
        }
        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            fail(c, "Execution connection closed")
            return null
        }
        override fun onError(webSocket: WebSocket, error: Throwable) { fail(c, "Execution connection failed") }
    }

    // Caller holds gate. Selecting CLOSING is the linearization point: cancellation,
    // disconnect or deadline that wins first cannot later produce a test result.
    // A selected result is committed once, even if delivery to the browser subsequently fails.
    private fun selectTestResultLocked(c: Connection, run: TestRun, success: Boolean, errors: List<ValidationError>) {
        if (c.phase != Phase.READY || c.testRun !== run || c.cancelRequested) return
        if (!c.socket.isOpen) { closeLocked(c, null); return }
        if (c.tokenExpiry?.isAfter(Instant.now()) != true ||
            System.nanoTime() - c.executionDeadlineNanos >= 0) {
            closeLocked(c, event("TIMED_OUT", "Execution timed out"))
            return
        }
        val execution = ExecutionResponse(success, run.outputs.toList(), errors.toList())
        val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - run.startedAt)
        closeLocked(c, null) {
            try {
                val result = progressive.complete(run.prepared, execution, duration)
                mapper.writeValueAsString(mapOf("type" to "TEST_RESULT", "result" to result))
            } catch (ex: ResponseStatusException) {
                if (ex.statusCode.value() in setOf(404, 409))
                    event("FAILED", "Snippet or test changed during execution")
                else event("FAILED", "Test result unavailable")
            } catch (_: Exception) { event("FAILED", "Test result unavailable") }
        }
    }

    private fun sendBrowser(c: Connection, payload: String) {
        synchronized(c.browserWriteLock) {
            // If close is selected during an already in-flight write, the terminal write waits
            // for that write. New ordinary writes cannot start after the terminal selection.
            if (isActive(c) && c.socket.isOpen) c.socket.sendMessage(TextMessage(payload))
        }
    }

    private fun event(type: String, text: String): String = mapper.writeValueAsString(mapOf("type" to type, "text" to text))

    private fun fail(c: Connection, text: String) {
        synchronized(gate) { closeLocked(c, event("FAILED", text)) }
    }

    // Called only with gate held. The executor cannot be saturated: there is at most one
    // close task per admitted connection, and all those connections retain their capacity.
    // shutdown() stops admissions and queues all closures before shutting down closers.
    private fun closeLocked(c: Connection, terminalPayload: String?, completion: (() -> String)? = null) {
        if (c.phase == Phase.CLOSING) return
        c.phase = Phase.CLOSING
        c.pendingRequestId = null
        c.deadline?.cancel(false)
        c.deadline = null
        c.work++
        closers.execute { closeTransport(c, terminalPayload, completion) }
    }

    private fun closeTransport(c: Connection, terminalPayload: String?, completion: (() -> String)?) {
        try {
            val (handshake, downstream) = synchronized(gate) {
                (c.handshake to c.downstream).also { c.handshake = null; c.downstream = null }
            }
            runCatching { handshake?.cancel(true) }
            runCatching { downstream?.abort() }
            // No DB operation under gate or a network lock. Capacity stays reserved.
            val payload = completion?.invoke() ?: terminalPayload
            synchronized(c.browserWriteLock) {
                if (payload != null && c.socket.isOpen) {
                    runCatching { c.socket.sendMessage(TextMessage(payload)) }
                }
                runCatching { if (c.socket.isOpen) c.socket.close() }
            }
        } finally { finishWork(c) }
    }

    private fun finishWork(c: Connection): Unit = synchronized(gate) {
        check(c.work > 0) { "Unbalanced gateway work registration" }
        c.work--
        if (c.phase == Phase.CLOSING && c.work == 0 && connections.remove(c.socket.id) != null) {
            val user = c.user
            if (user == null) unauthenticated--
            else users.computeIfPresent(user) { _, count -> if (count <= 1) null else count - 1 }
        }
    }

    private fun cleanup(session: WebSocketSession): Unit = synchronized(gate) {
        connections[session.id]?.let { closeLocked(it, null) }
    }

    override fun afterConnectionClosed(session: WebSocketSession, status: CloseStatus) { cleanup(session) }
    override fun handleTransportError(session: WebSocketSession, exception: Throwable) { cleanup(session) }

    @PreDestroy
    fun shutdown() {
        synchronized(gate) {
            if (!accepting) return
            accepting = false
            connections.values.toList().forEach { closeLocked(it, null) }
        }
        timers.shutdownNow()
        workers.shutdownNow().forEach {
            when (it) {
                is InitTask -> it.discard()
                is AutoInputTask -> it.discard()
            }
        }
        // Do not discard queued closures: every queued task owns a capacity registration.
        closers.shutdown()
        try { closers.awaitTermination(12, TimeUnit.SECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }
}
