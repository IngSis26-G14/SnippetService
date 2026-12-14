package com.snippetsearcher.snippet.client

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import jakarta.annotation.PreDestroy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@Component
@ConditionalOnProperty(name = ["app.execution.gateway.enabled"], havingValue = "true")
class PrintScriptInteractiveClient(
    @Value("\${services.printscript.base-url}") baseUrl: String,
    @Value("\${services.api-key}") private val apiKey: String,
    @Value("\${app.execution.gateway.upstream-connect-timeout-ms:5000}") private val connectTimeoutMs: Long,
    @Value("\${app.execution.gateway.max-connections:16}") maxConnections: Int,
) {
    private val destination: URI = URI.create(baseUrl).let { base ->
        require(base.scheme in setOf("http", "https") && base.host != null)
        URI(base.scheme.let { if (it == "https") "wss" else "ws" }, null,
            base.host, base.port, "/internal/printscript/execution", null, null)
    }
    private val io = ThreadPoolExecutor(maxConnections, maxConnections, 0, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(maxConnections * 4)) { task -> Thread(task, "gateway-upstream").apply { isDaemon = true } }
    private val client = HttpClient.newBuilder().executor(io)
        .connectTimeout(Duration.ofMillis(connectTimeoutMs)).build()

    init {
        require(apiKey.isNotBlank())
        require(connectTimeoutMs in 100..30_000)
        require(maxConnections in 1..256)
    }

    fun connect(listener: WebSocket.Listener): CompletableFuture<WebSocket> =
        client.newWebSocketBuilder()
            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
            .header("X-API-Key", apiKey)
            .buildAsync(destination, listener)

    @PreDestroy
    fun shutdown() {
        client.shutdownNow()
        io.shutdownNow()
    }
}
