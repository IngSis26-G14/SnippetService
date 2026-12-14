package com.snippetsearcher.snippet.websocket

import com.snippetsearcher.snippet.client.PrintScriptInteractiveClient
import com.snippetsearcher.snippet.service.InteractiveExecutionGatewayService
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
import java.util.concurrent.atomic.AtomicInteger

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
) : TextWebSocketHandler() {
    init {
        require(maxConnections in 1..256 && maxPerUser in 1..maxConnections)
        require(maxUnauthenticated in 1..maxConnections)
        require(startTimeoutMs in 100..300_000 && connectTimeoutMs in 100..30_000)
        require(maxDurationMs in 100..3_600_000)
    }

    private class Connection(val socket: WebSocketSession) {
        val closed = AtomicBoolean()
        val terminal = AtomicBoolean()
        val work = AtomicInteger()
        val writeLock = Any()
        val stateLock = Any()
        @Volatile var started = false
        @Volatile var ready = false
        @Volatile var user: String? = null
        @Volatile var downstream: WebSocket? = null
        @Volatile var handshake: CompletableFuture<WebSocket>? = null
        @Volatile var deadline: ScheduledFuture<*>? = null
        @Volatile var pendingRequestId: Long? = null
    }

    private val gate = Any()
    private val connections = mutableMapOf<String, Connection>()
    private var unauthenticated = 0
    private val users = mutableMapOf<String, Int>()
    private val workers = ThreadPoolExecutor(maxConnections, maxConnections, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(maxConnections)) { task -> Thread(task, "gateway-init").apply { isDaemon = true } }
    private val timers = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

    private inner class InitTask(val connection: Connection, val token: String, val id: UUID) : Runnable {
        private val finished = AtomicBoolean()
        override fun run() {
            try { initialize(connection, token, id) }
            catch (_: Exception) { if (!connection.closed.get()) fail(connection, "Execution unavailable") }
            finally { finishOnce() }
        }
        fun discard() = finishOnce()
        private fun finishOnce() { if (finished.compareAndSet(false, true)) finishWork(connection) }
    }

    override fun afterConnectionEstablished(session: WebSocketSession) {
        session.textMessageSizeLimit = 16_384
        (session as? StandardWebSocketSession)?.nativeSession?.userProperties?.apply {
            put(Constants.BLOCKING_SEND_TIMEOUT_PROPERTY, 5_000L)
            put(Constants.SESSION_CLOSE_TIMEOUT_PROPERTY, 5_000L)
        }
        val c = Connection(session)
        synchronized(gate) {
            if (connections.size >= maxConnections || unauthenticated >= maxUnauthenticated) {
                session.close(CloseStatus.SERVICE_OVERLOAD)
                return
            }
            connections[session.id] = c
            unauthenticated++
        }
        try {
            synchronized(c.stateLock) {
                if (!c.closed.get()) c.deadline = timers.schedule({
                    if (!c.ready) fail(c, "Initialization timed out", "TIMED_OUT")
                },
                    startTimeoutMs, TimeUnit.MILLISECONDS)
            }
        } catch (_: RuntimeException) { cleanup(c) }
    }

    override fun handleTextMessage(session: WebSocketSession, message: TextMessage) {
        val c = synchronized(gate) { connections[session.id] } ?: return
        if (c.closed.get()) return
        if (message.payloadLength > 16_384) { fail(c, "Invalid command"); return }
        try {
            val node = mapper.readTree(message.payload)
            if (!node.isObject || !node.path("type").isTextual) throw IllegalArgumentException()
            when (node.path("type").asText()) {
                "START" -> {
                    if (c.started || !node.path("accessToken").isTextual || !node.path("snippetId").isTextual)
                        throw IllegalArgumentException()
                    val token = node.path("accessToken").asText()
                    val id = UUID.fromString(node.path("snippetId").asText())
                    if (token.isBlank() || token.length > 8_192) throw IllegalArgumentException()
                    synchronized(c.stateLock) {
                        if (c.closed.get() || c.started) throw IllegalArgumentException()
                        c.started = true
                    }
                    c.work.incrementAndGet()
                    val task = InitTask(c, token, id)
                    try { workers.execute(task) }
                    catch (_: RuntimeException) { task.discard(); fail(c, "Execution unavailable") }
                }
                "INPUT" -> {
                    val requestId = node.path("requestId")
                    val value = node.path("value")
                    synchronized(c.stateLock) {
                        if (!c.ready || !requestId.isIntegralNumber || requestId.longValue() <= 0 ||
                            c.pendingRequestId != requestId.longValue() ||
                            !value.isTextual || value.asText().length > 4_096 || value.asText().any { it == '\n' || it == '\r' })
                            throw IllegalArgumentException()
                        c.pendingRequestId = null
                        sendDownstream(c, mapOf("type" to "INPUT", "requestId" to requestId.longValue(), "value" to value.asText()))
                    }
                }
                "CANCEL" -> {
                    if (!c.ready) throw IllegalArgumentException()
                    sendDownstream(c, mapOf("type" to "CANCEL"))
                }
                else -> throw IllegalArgumentException()
            }
        } catch (_: Exception) { fail(c, "Invalid command") }
    }

    private fun initialize(c: Connection, token: String, id: UUID) {
        val (jwt, source) = gateway.authorizeAndLoad(token, id) { !c.closed.get() && c.socket.isOpen }
        synchronized(gate) {
            if (c.closed.get()) return
            val count = users[source.userId] ?: 0
            if (count >= maxPerUser) { fail(c, "Connection limit reached"); return }
            users[source.userId] = count + 1
            unauthenticated--
            c.user = source.userId
        }
        val expiry = jwt.expiresAt ?: run { fail(c, "Authentication expired"); return }
        if (!expiry.isAfter(Instant.now())) { fail(c, "Authentication expired"); return }
        if (c.closed.get()) return
        val downstreamListener = DownstreamListener(c)
        val future = upstream.connect(downstreamListener)
        c.handshake = future
        future.whenComplete { socket, _ -> if (socket != null && c.closed.get()) socket.abort() }
        val socket = future.get(connectTimeoutMs, TimeUnit.MILLISECONDS)
        synchronized(c.stateLock) {
            if (c.closed.get()) { socket.abort(); return }
            c.downstream = socket
            socket.sendText(mapper.writeValueAsString(mapOf(
                "type" to "START", "version" to source.version, "content" to source.content,
            )), true).orTimeout(5, TimeUnit.SECONDS).get(6, TimeUnit.SECONDS)
            if (c.closed.get()) { socket.abort(); return }
            c.ready = true
            c.deadline?.cancel(false)
            val remaining = Duration.between(Instant.now(), expiry).toMillis()
            if (remaining <= 0) { fail(c, "Authentication expired"); return }
            c.deadline = timers.schedule({ fail(c, "Execution timed out", "TIMED_OUT") },
                minOf(maxDurationMs, remaining), TimeUnit.MILLISECONDS)
        }
    }

    private fun sendDownstream(c: Connection, command: Map<String, Any>) {
        synchronized(c.stateLock) {
            if (c.closed.get()) return
            c.downstream?.sendText(mapper.writeValueAsString(command), true)
                ?.orTimeout(5, TimeUnit.SECONDS)?.get(6, TimeUnit.SECONDS)
                ?: throw IllegalStateException()
        }
    }

    private inner class DownstreamListener(private val c: Connection) : WebSocket.Listener {
        private val partial = StringBuilder()
        override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            c.work.incrementAndGet()
            try {
                partial.append(data)
                if (partial.length > 1_048_576) { fail(c, "Downstream protocol error"); return null }
                if (last) {
                    val payload = partial.toString(); partial.setLength(0)
                    val node = mapper.readTree(payload)
                    if (!node.isObject || !node.path("type").isTextual) throw IllegalArgumentException()
                    val type = node.path("type").asText()
                    if (type !in setOf("OUTPUT", "INPUT_REQUIRED", "COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT"))
                        throw IllegalArgumentException()
                    if (type == "INPUT_REQUIRED") {
                        val requestId = node.path("requestId")
                        if (!requestId.isIntegralNumber || requestId.longValue() <= 0) throw IllegalArgumentException()
                        synchronized(c.stateLock) { c.pendingRequestId = requestId.longValue() }
                    }
                    if (type in setOf("COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT")) terminal(c, payload)
                    else if (!c.closed.get()) sendBrowser(c, payload)
                }
                webSocket.request(1)
            } catch (_: Exception) { fail(c, "Downstream protocol error") }
            finally { finishWork(c) }
            return null
        }
        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            if (!c.terminal.get()) fail(c, "Execution connection closed") else cleanup(c)
            return null
        }
        override fun onError(webSocket: WebSocket, error: Throwable) { fail(c, "Execution connection failed") }
    }

    private fun sendBrowser(c: Connection, payload: String) {
        synchronized(c.writeLock) {
            if (!c.closed.get() && c.socket.isOpen) c.socket.sendMessage(TextMessage(payload))
        }
    }

    private fun terminal(c: Connection, payload: String) {
        if (!c.terminal.compareAndSet(false, true)) return
        try { sendBrowser(c, payload) } catch (_: Exception) { /* connection is closing */ }
        cleanup(c)
    }

    private fun fail(c: Connection, text: String, type: String = "FAILED") {
        terminal(c, mapper.writeValueAsString(mapOf("type" to type, "text" to text)))
    }

    private fun cleanup(c: Connection) {
        if (c.closed.compareAndSet(false, true)) {
            c.deadline?.cancel(false)
            c.deadline = null
            c.handshake?.cancel(true)
            c.downstream?.abort()
            runCatching { c.socket.close() }
        }
        releaseIfIdle(c)
    }

    private fun finishWork(c: Connection) { c.work.decrementAndGet(); releaseIfIdle(c) }

    private fun releaseIfIdle(c: Connection) {
        if (!c.closed.get() || c.work.get() != 0) return
        synchronized(gate) {
            if (connections.remove(c.socket.id) != null) {
                val user = c.user
                if (user == null) unauthenticated--
                else users.computeIfPresent(user) { _, count -> if (count <= 1) null else count - 1 }
            }
        }
    }

    override fun afterConnectionClosed(session: WebSocketSession, status: CloseStatus) {
        synchronized(gate) { connections[session.id] }?.let(::cleanup)
    }
    override fun handleTransportError(session: WebSocketSession, exception: Throwable) {
        synchronized(gate) { connections[session.id] }?.let(::cleanup)
    }

    @PreDestroy
    fun shutdown() {
        synchronized(gate) { connections.values.toList() }.forEach(::cleanup)
        workers.shutdownNow().forEach { (it as? InitTask)?.discard() }
        timers.shutdownNow()
    }
}
