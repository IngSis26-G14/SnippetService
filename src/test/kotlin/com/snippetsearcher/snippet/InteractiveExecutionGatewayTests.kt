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
        override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            if (last) messages.put(data.toString())
            webSocket.request(1)
            return null
        }
        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closed.complete(Unit); return null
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
        start(b)
        assertContains(br.next(), "INPUT_REQUIRED")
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
        val (first, _) = connect()
        val (second, _) = connect()
        val third = runCatching { connect() }
        third.getOrNull()?.second?.closed?.get(5, TimeUnit.SECONDS)
        first.abort(); second.abort()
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
                "CANCEL" -> session.close(CloseStatus.NORMAL)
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
