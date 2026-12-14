package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptInteractiveClient
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.models.Language
import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.OwnershipLifecycle
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.annotation.Order
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.*
import org.springframework.security.oauth2.core.*
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.config.annotation.WebSocketConfigurer
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry
import org.springframework.web.socket.handler.TextWebSocketHandler
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.security.KeyPairGenerator
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.snippetsearcher.snippet.service.InteractiveExecutionGatewayService
import com.snippetsearcher.snippet.service.InteractiveSource
import com.snippetsearcher.snippet.websocket.InteractiveExecutionWebSocketHandler
import java.util.concurrent.TimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.springframework.test.util.ReflectionTestUtils
import kotlin.test.*

@Testcontainers
@Import(InteractiveExecutionGatewayTests.TestWebSocketConfig::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.config.import=", "app.execution.gateway.enabled=true",
    "app.execution.gateway.max-connections=3", "app.execution.gateway.max-unauthenticated=2",
    "app.execution.gateway.max-connections-per-user=1", "app.execution.gateway.start-timeout-ms=1500",
    "app.redis.consumer.enabled=false", "app.redis.recovery.enabled=false",
    "app.ownership.reconciliation.enabled=false", "app.outbox.enabled=false",
    "app.analysis.producers.enabled=false",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.invalid/",
    "spring.security.oauth2.resourceserver.jwt.audiences=test",
    "auth0.claims-namespace=test", "cors.allowed-origins=http://localhost:3000",
    "services.asset.base-url=http://localhost.invalid", "services.auth.base-url=http://localhost.invalid",
    "services.printscript.base-url=http://localhost.invalid", "services.api-key=test-key",
])
class InteractiveExecutionGatewayTests {
    @Value("\${local.server.port}") private var port: Int = 0
    @Autowired private lateinit var upstream: UpstreamHandler
    @Autowired private lateinit var encoder: JwtEncoder
    @MockitoBean private lateinit var auth: AuthServiceClient
    @MockitoBean private lateinit var assets: AssetServiceClient
    @MockitoBean private lateinit var snippets: SnippetRepository
    @MockitoBean private lateinit var lifecycle: OwnershipLifecycle
    @MockitoBean private lateinit var interactiveClient: PrintScriptInteractiveClient
    private val id = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val source = "println(1);"
    private val browser = HttpClient.newHttpClient()
    private var testClient: PrintScriptInteractiveClient? = null

    private class Receiver : WebSocket.Listener {
        val messages = LinkedBlockingQueue<String>()
        val closed = CompletableFuture<Unit>()
        val closeCode = CompletableFuture<Int>()
        override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
        private val partial = StringBuilder()
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            partial.append(data)
            if (last) { messages.put(partial.toString()); partial.setLength(0) }
            webSocket.request(1)
            return null
        }
        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closeCode.complete(statusCode); closed.complete(Unit); return null
        }
        override fun onError(webSocket: WebSocket, error: Throwable) { closed.complete(Unit) }
        fun next(): String = messages.poll(5, TimeUnit.SECONDS) ?: error("Timed out waiting for gateway event")
    }

    private fun token(subject: String = "owner", issuer: String = "https://issuer.invalid/",
                      audience: String = "test", human: Boolean = true,
                      expiry: Instant = Instant.now().plusSeconds(60)): String {
        val claims = JwtClaimsSet.builder().issuer(issuer).subject(subject).audience(listOf(audience))
            .issuedAt(minOf(Instant.now(), expiry.minusSeconds(1))).expiresAt(expiry).claim("test/user", human).build()
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).tokenValue
    }

    private fun setupAuthorized() {
        testClient = PrintScriptInteractiveClient("http://127.0.0.1:$port", "test-key", 5000, 3)
        Mockito.`when`(lifecycle.requireActive(id)).thenReturn("owner")
        Mockito.`when`(auth.getPermission(Mockito.eq(id) ?: id, Mockito.any(Jwt::class.java) ?: jwtPlaceholder()))
            .thenReturn(PermissionCheckResponse(id, "owner", "READ", true, false, false))
        val snippet = Snippet(id, "example", "/v1/asset/snippets/$revision.ps", revision,
            Language(UUID.randomUUID(), "PrintScript"), null, "1.1", LocalDateTime.now(), LocalDateTime.now())
        Mockito.`when`(snippets.findByIdWithLanguage(id)).thenReturn(snippet)
        Mockito.`when`(assets.getAsset("$revision.ps")).thenReturn(source)
        Mockito.doAnswer { call ->
            testClient!!.connect(call.getArgument(0))
        }.`when`(interactiveClient).connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
    }

    private fun jwtPlaceholder(): Jwt = Jwt.withTokenValue("placeholder").header("alg", "none").subject("owner").build()
    private fun connect(origin: String = "http://localhost:3000"): Pair<WebSocket, Receiver> {
        val receiver = Receiver()
        val socket = browser.newWebSocketBuilder().header("Origin", origin)
            .buildAsync(URI("ws://127.0.0.1:$port/ws/snippets/execution"), receiver).get(5, TimeUnit.SECONDS)
        return socket to receiver
    }
    private fun send(socket: WebSocket, value: String) { socket.sendText(value, true).get(5, TimeUnit.SECONDS) }
    private fun start(socket: WebSocket, token: String = token(), snippetId: UUID = id) = send(socket,
        """{"type":"START","accessToken":"$token","snippetId":"$snippetId"}""")

    @AfterEach fun resetUpstream() { testClient?.shutdown(); testClient=null; upstream.reset() }

    @Test fun authorizedSourceAndInternalCredential() {
        setupAuthorized()
        val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "OUTPUT")
        assertEquals("println(1);", upstream.starts.poll(5, TimeUnit.SECONDS)?.let { upstream.mapper.readTree(it).path("content").asText() })
        assertEquals("test-key", upstream.apiKeys.poll(5, TimeUnit.SECONDS))
        assertEquals("1.1", upstream.mapper.readTree(upstream.lastStart).path("version").asText())
        assertFalse(upstream.lastStart.contains("accessToken"))
        socket.abort()
    }

    @Test fun multipleInputsAndOrderedEvents() {
        setupAuthorized(); val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "OUTPUT")
        assertContains(receiver.next(), "\"requestId\":1")
        send(socket, """{"type":"INPUT","requestId":1,"value":""}""")
        assertContains(receiver.next(), "OUTPUT")
        assertContains(receiver.next(), "\"requestId\":2")
        send(socket, """{"type":"INPUT","requestId":2,"value":"answer"}""")
        assertContains(receiver.next(), "COMPLETED")
        receiver.closed.get(5, TimeUnit.SECONDS)
    }

    @Test fun missingAndInvalidTokensFailBeforeDownstream() {
        setupAuthorized(); val (a, ar) = connect(); send(a, """{"type":"START","accessToken":"bad","snippetId":"$id"}""")
        assertContains(ar.next(), "FAILED")
        val (b, br) = connect(); send(b, """{"type":"START","snippetId":"$id"}""")
        assertContains(br.next(), "FAILED")
        assertTrue(upstream.starts.isEmpty())
    }

    @Test fun cryptographicJwtClaimsAreValidated() {
        setupAuthorized()
        for (bad in listOf(token(issuer="https://other.invalid/"), token(audience="wrong"),
            token(expiry=Instant.now().minusSeconds(1)), "not-a-signed-jwt")) {
            val (socket, receiver) = connect(); start(socket, bad)
            assertContains(receiver.next(), "FAILED")
            receiver.closed.get(5, TimeUnit.SECONDS)
        }
        assertTrue(upstream.starts.isEmpty())
    }

    @Test fun nonHumanTokenFails() {
        setupAuthorized(); val (socket, receiver) = connect(); start(socket, token(human=false))
        assertContains(receiver.next(), "FAILED"); assertTrue(upstream.starts.isEmpty())
    }

    @Test fun missingReadPermissionFails() {
        setupAuthorized()
        Mockito.`when`(auth.getPermission(Mockito.eq(id) ?: id, Mockito.any(Jwt::class.java) ?: jwtPlaceholder()))
            .thenReturn(PermissionCheckResponse(id, "owner", "NONE", false, false, false))
        val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "FAILED"); assertTrue(upstream.starts.isEmpty())
    }

    @Test fun pendingAndDeletedSnippetsFail() {
        setupAuthorized(); Mockito.doThrow(IllegalStateException("pending")).`when`(lifecycle).requireActive(id)
        val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "FAILED"); assertTrue(upstream.starts.isEmpty())
    }

    @Test fun duplicateStartAndInputBeforeStartFail() {
        setupAuthorized(); val (a, ar) = connect()
        send(a, """{"type":"INPUT","requestId":1,"value":"x"}""")
        assertContains(ar.next(), "FAILED")
        val (b, br) = connect(); start(b); assertContains(br.next(), "OUTPUT")
        assertContains(br.next(), "INPUT_REQUIRED")
        start(b)
        assertContains(br.next(), "FAILED")
    }

    @Test fun malformedAndUnsupportedCommandsFail() {
        val (a, ar) = connect(); send(a, "{" ); assertContains(ar.next(), "FAILED")
        val (b, br) = connect(); send(b, """{"type":"BOGUS"}"""); assertContains(br.next(), "FAILED")
    }

    @Test fun unexpectedDownstreamCloseIsFailure() {
        setupAuthorized(); upstream.mode = "close"
        val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "FAILED")
        receiver.closed.get(5, TimeUnit.SECONDS)
    }

    @Test fun explicitDownstreamFailurePassesThrough() {
        setupAuthorized(); upstream.mode = "fail"
        val (socket, receiver) = connect(); start(socket)
        assertContains(receiver.next(), "FAILED")
    }

    @Test fun browserDisconnectClosesDownstream() {
        setupAuthorized(); upstream.mode = "hold"
        val (socket, receiver) = connect(); start(socket)
        upstream.starts.poll(5, TimeUnit.SECONDS) ?: error("No downstream start")
        socket.abort()
        assertTrue(upstream.closed.poll(5, TimeUnit.SECONDS) != null)
    }

    @Test fun invalidOriginIsRejected() {
        assertFails { connect("https://evil.invalid") }
    }

    @Test fun authenticationDeadlineReleasesCapacity() {
        val (socket, receiver) = connect()
        assertContains(receiver.next(), "TIMED_OUT")
        receiver.closed.get(5, TimeUnit.SECONDS)
        val (next, _) = connect(); next.abort(); socket.abort()
    }

    @Test fun connectionAndPerUserLimits() {
        setupAuthorized(); upstream.mode = "hold"
        val (a, ar) = connect(); start(a)
        upstream.starts.poll(5, TimeUnit.SECONDS) ?: error("No first start")
        val (b, br) = connect(); start(b)
        assertContains(br.next(), "FAILED")
        a.abort(); b.abort()
        assertTrue(upstream.closed.poll(5, TimeUnit.SECONDS) != null)
    }

    @Test fun jwtExpirationTerminatesExecution() {
        setupAuthorized(); upstream.mode = "hold"
        val (socket, receiver) = connect(); start(socket, token(expiry=Instant.now().plusSeconds(2)))
        assertContains(receiver.next(), "TIMED_OUT")
    }

    @Test fun validlySignedTokenFromAnotherKeyIsRejected() {
        setupAuthorized()
        val otherPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val otherKey = RSAKey.Builder(otherPair.public as java.security.interfaces.RSAPublicKey)
            .privateKey(otherPair.private as java.security.interfaces.RSAPrivateKey).build()
        val otherEncoder = NimbusJwtEncoder(ImmutableJWKSet(JWKSet(otherKey)))
        val claims = JwtClaimsSet.builder().issuer("https://issuer.invalid/").subject("owner")
            .audience(listOf("test")).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
            .claim("test/user", true).build()
        val wrongSignature = otherEncoder.encode(
            JwtEncoderParameters.from(JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).tokenValue
        val (socket, receiver) = connect(); start(socket, wrongSignature)
        assertContains(receiver.next(), "FAILED")
        assertTrue(upstream.starts.isEmpty())
    }

    @Test fun browserDisconnectDuringAssetRetrievalDoesNotStartDownstream() {
        setupAuthorized()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            source
        }.`when`(assets).getAsset("$revision.ps")
        val (socket, receiver) = connect(); start(socket)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
        receiver.closed.get(5, TimeUnit.SECONDS)
        release.countDown()
        Mockito.verify(interactiveClient, Mockito.after(500).never())
            .connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
        assertTrue(upstream.starts.isEmpty())
    }

    @Test fun disconnectDuringDownstreamHandshakeAbortsLateSocket() {
        setupAuthorized()
        val entered = CountDownLatch(1)
        val pending = object : CompletableFuture<WebSocket>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        }
        Mockito.doAnswer { entered.countDown(); pending }.`when`(interactiveClient)
            .connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
        val (browserSocket, _) = connect(); start(browserSocket)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        browserSocket.abort()
        val lateSocket = Mockito.mock(WebSocket::class.java)
        pending.complete(lateSocket)
        Mockito.verify(lateSocket, Mockito.timeout(5000).atLeastOnce()).abort()
    }

    @Test fun unauthenticatedConnectionLimitIsIndependent() {
        val (first, firstReceiver) = connect()
        val (second, secondReceiver) = connect()
        try {
            assertOverloaded()
            first.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
            firstReceiver.closed.get(5, TimeUnit.SECONDS)
            val (replacement, _) = connectWhenCapacityAvailable()
            replacement.abort()
        } finally { first.abort(); second.abort() }
    }

    @Test fun oneBrowserCannotSupplyInputToAnotherExecution() {
        setupAuthorized(); upstream.mode = "hold"
        val (first, firstReceiver) = connect(); start(first)
        upstream.starts.poll(5, TimeUnit.SECONDS) ?: error("First execution did not start")
        val (second, _) = connect(); start(second, token(subject="reader"))
        upstream.starts.poll(5, TimeUnit.SECONDS) ?: error("Second execution did not start")
        send(first, """{"type":"INPUT","requestId":1,"value":"wrong session"}""")
        assertContains(firstReceiver.next(), "FAILED")
        assertFalse(second.isOutputClosed)
        second.abort()
    }

    private fun assertOverloaded() {
        val (socket, receiver) = connect()
        try { assertEquals(1013, receiver.closeCode.get(5, TimeUnit.SECONDS)) }
        finally { socket.abort() }
    }

    private fun connectWhenCapacityAvailable(): Pair<WebSocket, Receiver> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val candidate = connect()
            try {
                assertEquals(1013, candidate.second.closeCode.get(100, TimeUnit.MILLISECONDS))
                candidate.first.abort()
            } catch (_: TimeoutException) { return candidate }
        }
        error("Connection capacity did not become available")
    }

    @Test fun explicitCancelForwardsTerminalEvent() {
        setupAuthorized(); upstream.mode = "hold"
        val (socket, receiver) = connect()
        try {
            start(socket)
            assertNotNull(upstream.starts.poll(5, TimeUnit.SECONDS))
            send(socket, """{"type":"CANCEL"}""")
            assertContains(receiver.next(), "CANCELLED")
            receiver.closed.get(5, TimeUnit.SECONDS)
            assertTrue(receiver.messages.isEmpty())
            assertNotNull(upstream.closed.poll(5, TimeUnit.SECONDS))
        } finally { socket.abort() }
    }

    @Test fun globalConnectionLimitIsIndependentAndReusable() {
        setupAuthorized(); upstream.mode = "hold"
        val opened = mutableListOf<Pair<WebSocket, Receiver>>()
        try {
            repeat(3) { index ->
                val connection = connect()
                opened.add(connection)
                start(connection.first, token(subject = "user-$index"))
                assertNotNull(upstream.starts.poll(5, TimeUnit.SECONDS))
            }
            // All three admitted sessions are authenticated and use distinct users.
            assertOverloaded()
            val first = opened.first()
            first.first.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS)
            first.second.closed.get(5, TimeUnit.SECONDS)
            assertNotNull(upstream.closed.poll(5, TimeUnit.SECONDS))
            val replacement = connectWhenCapacityAvailable()
            opened.add(replacement)
            start(replacement.first, token(subject = "replacement"))
            assertNotNull(upstream.starts.poll(5, TimeUnit.SECONDS))
        } finally { opened.forEach { it.first.abort() } }
    }

    @Test fun successfulStartSurvivesObsoleteInitializationDeadline() {
        setupAuthorized(); upstream.mode = "normal"
        val (socket, receiver) = connect()
        try {
            start(socket)
            assertContains(receiver.next(), "OUTPUT")
            assertContains(receiver.next(), "INPUT_REQUIRED")
            // No event is expected past the configured 1500 ms initialization deadline.
            assertNull(receiver.messages.poll(1800, TimeUnit.MILLISECONDS))
            assertFalse(receiver.closed.isDone)
            send(socket, """{"type":"CANCEL"}""")
            assertContains(receiver.next(), "CANCELLED")
            receiver.closed.get(5, TimeUnit.SECONDS)
        } finally { socket.abort() }
    }

    @Test fun initializationTimeoutPreventsLateDownstreamStart() {
        setupAuthorized()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(8, TimeUnit.SECONDS))
            source
        }.`when`(assets).getAsset("$revision.ps")
        val (socket, receiver) = connect()
        try {
            start(socket)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertContains(receiver.next(), "TIMED_OUT")
            receiver.closed.get(5, TimeUnit.SECONDS)
            release.countDown()
            Mockito.verify(interactiveClient, Mockito.after(500).never())
                .connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
            assertTrue(upstream.starts.isEmpty())
        } finally { release.countDown(); socket.abort() }
    }

    private fun mockBrowser(name: String): WebSocketSession = Mockito.mock(WebSocketSession::class.java).also {
        Mockito.`when`(it.id).thenReturn(name)
        Mockito.`when`(it.isOpen).thenReturn(true)
    }

    @Test fun disconnectedInitializationRetainsCapacityUntilWorkFinishes() {
        val gateway = Mockito.mock(InteractiveExecutionGatewayService::class.java)
        val client = Mockito.mock(PrintScriptInteractiveClient::class.java)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        Mockito.doAnswer {
            entered.countDown()
            try {
                check(release.await(8, TimeUnit.SECONDS))
                throw IllegalStateException("Authorization interrupted by test")
            } finally { finished.countDown() }
        }.`when`(gateway).authorizeAndLoad(Mockito.anyString(), Mockito.eq(id) ?: id,
            Mockito.any<() -> Boolean>() ?: { true })
        val handler = InteractiveExecutionWebSocketHandler(gateway, client, upstream.mapper, 1, 1, 1, 10_000, 5_000, 10_000)
        val first = mockBrowser("first")
        try {
            handler.afterConnectionEstablished(first)
            handler.handleMessage(first, TextMessage("""{"type":"START","accessToken":"token","snippetId":"$id"}"""))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            handler.afterConnectionClosed(first, CloseStatus.NORMAL)
            Mockito.verify(first, Mockito.timeout(5000)).close()
            val excess = mockBrowser("excess")
            handler.afterConnectionEstablished(excess)
            Mockito.verify(excess).close(CloseStatus.SERVICE_OVERLOAD)
            val timers = ReflectionTestUtils.getField(handler, "timers") as ScheduledThreadPoolExecutor
            assertTrue(timers.queue.isEmpty())
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            Mockito.verify(client, Mockito.never()).connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
        } finally { release.countDown(); handler.shutdown() }
    }

    @Test fun blockedBrowserOutputCannotBlockDeadlineSelectionOrFollowTerminalEvent() {
        val gateway = Mockito.mock(InteractiveExecutionGatewayService::class.java)
        val client = Mockito.mock(PrintScriptInteractiveClient::class.java)
        val downstream = Mockito.mock(WebSocket::class.java)
        val listener = CompletableFuture<WebSocket.Listener>()
        val ready = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val messages = LinkedBlockingQueue<String>()
        val terminalDelivered = CountDownLatch(1)
        val browserSocket = mockBrowser("blocked")
        val jwt = Jwt.withTokenValue("test-token").header("alg", "RS256").subject("owner")
            .expiresAt(Instant.now().plusSeconds(60)).build()
        Mockito.doReturn(jwt to InteractiveSource(source, "1.1", revision, "owner"))
            .`when`(gateway).authorizeAndLoad(Mockito.anyString(), Mockito.eq(id) ?: id,
                Mockito.any<() -> Boolean>() ?: { true })
        Mockito.doAnswer { call ->
            listener.complete(call.getArgument(0))
            CompletableFuture.completedFuture(downstream)
        }.`when`(client).connect(Mockito.any(WebSocket.Listener::class.java) ?: object : WebSocket.Listener {})
        Mockito.`when`(downstream.sendText(Mockito.anyString(), Mockito.eq(true)))
            .thenReturn(CompletableFuture.completedFuture(downstream))
        Mockito.doAnswer { ready.countDown(); null }.`when`(downstream).request(1)
        Mockito.doAnswer { call ->
            val payload = call.getArgument<TextMessage>(0).payload
            if (payload.contains("OUTPUT")) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            messages.add(payload)
            if (payload.contains("TIMED_OUT")) terminalDelivered.countDown()
            null
        }.`when`(browserSocket).sendMessage(Mockito.any(TextMessage::class.java) ?: TextMessage(""))
        val handler = InteractiveExecutionWebSocketHandler(gateway, client, upstream.mapper, 2, 1, 2, 1500, 5000, 1000)
        val outputThread = Thread {
            listener.get(5, TimeUnit.SECONDS).onText(downstream, """{"type":"OUTPUT","text":"first"}""", true)
        }.apply { isDaemon = true }
        try {
            handler.afterConnectionEstablished(browserSocket)
            handler.handleMessage(browserSocket, TextMessage("""{"type":"START","accessToken":"token","snippetId":"$id"}"""))
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            outputThread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // The timeout must select closure and abort upstream despite the blocked browser write.
            Mockito.verify(downstream, Mockito.timeout(5000).atLeastOnce()).abort()
            assertEquals(1L, terminalDelivered.count)
            // Simulate a late callback after selection of the terminal event.
            listener.get(5, TimeUnit.SECONDS).onText(downstream, """{"type":"OUTPUT","text":"late"}""", true)
            // A second connection's deadline must not wait for the first socket write.
            val other = mockBrowser("other")
            handler.afterConnectionEstablished(other)
            Mockito.verify(other, Mockito.timeout(5000)).close()
            release.countDown()
            assertTrue(terminalDelivered.await(5, TimeUnit.SECONDS))
            outputThread.join(5000)
            assertFalse(outputThread.isAlive)
            Mockito.verify(browserSocket, Mockito.timeout(5000)).close()
            assertEquals(listOf("OUTPUT", "TIMED_OUT"), messages.map { upstream.mapper.readTree(it).path("type").asText() })
            val timers = ReflectionTestUtils.getField(handler, "timers") as ScheduledThreadPoolExecutor
            assertTrue(timers.queue.isEmpty())
        } finally { release.countDown(); outputThread.join(5000); handler.shutdown() }
    }

    @TestConfiguration
    class TestWebSocketConfig(private val mapper: ObjectMapper) : WebSocketConfigurer {
        private val handler = UpstreamHandler(mapper)
        @Bean fun upstreamHandler() = handler
        override fun registerWebSocketHandlers(registry: WebSocketHandlerRegistry) {
            registry.addHandler(handler, "/internal/printscript/execution")
        }

        @Bean @Order(1)
        fun testUpstreamSecurity(http: HttpSecurity): SecurityFilterChain = http
            .securityMatcher("/internal/printscript/execution")
            .authorizeHttpRequests { it.anyRequest().permitAll() }
            .build()

        @Bean @Primary fun testEncoder(): JwtEncoder = NimbusJwtEncoder(ImmutableJWKSet(JWKSet(key)))
        @Bean @Primary fun testDecoder(): JwtDecoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build().apply {
            setJwtValidator(DelegatingOAuth2TokenValidator(JwtTimestampValidator(), JwtIssuerValidator("https://issuer.invalid/"),
                OAuth2TokenValidator { jwt -> if (jwt.audience?.contains("test") == true) OAuth2TokenValidatorResult.success()
                    else OAuth2TokenValidatorResult.failure(OAuth2Error("bad_audience")) }))
        }
    }

    class UpstreamHandler(val mapper: ObjectMapper) : TextWebSocketHandler() {
        val starts = LinkedBlockingQueue<String>()
        val apiKeys = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<String>()
        @Volatile var lastStart = ""
        @Volatile var mode = "normal"
        fun reset() { starts.clear(); apiKeys.clear(); closed.clear(); lastStart=""; mode="normal" }
        override fun afterConnectionEstablished(session: WebSocketSession) {
            apiKeys.put(session.handshakeHeaders.getFirst("X-API-Key") ?: "")
        }
        override fun handleTextMessage(session: WebSocketSession, message: TextMessage) {
            val node = mapper.readTree(message.payload)
            when (node.path("type").asText()) {
                "START" -> {
                    lastStart = message.payload; starts.put(message.payload)
                    when (mode) {
                        "close" -> session.close(CloseStatus.NORMAL)
                        "fail" -> session.sendMessage(TextMessage("""{"type":"FAILED","errors":[]}"""))
                        "hold" -> Unit
                        else -> {
                            session.sendMessage(TextMessage("""{"type":"OUTPUT","text":"hello"}"""))
                            session.sendMessage(TextMessage("""{"type":"INPUT_REQUIRED","text":"Name?","requestId":1}"""))
                        }
                    }
                }
                "INPUT" -> if (node.path("requestId").longValue() == 1L) {
                    session.sendMessage(TextMessage("""{"type":"OUTPUT","text":"next"}"""))
                    session.sendMessage(TextMessage("""{"type":"INPUT_REQUIRED","text":"Again?","requestId":2}"""))
                } else session.sendMessage(TextMessage("""{"type":"COMPLETED"}"""))
                "CANCEL" -> session.sendMessage(TextMessage("""{"type":"CANCELLED"}"""))
            }
        }
        override fun afterConnectionClosed(session: WebSocketSession, status: CloseStatus) { closed.put(session.id) }
    }

    companion object {
        private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        private val key = RSAKey.Builder(keys.public as java.security.interfaces.RSAPublicKey)
            .privateKey(keys.private as java.security.interfaces.RSAPrivateKey).build()
        @Container @JvmField val postgres = PostgreSQLContainer("postgres:16.6-alpine")
        @DynamicPropertySource @JvmStatic fun database(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }
}
