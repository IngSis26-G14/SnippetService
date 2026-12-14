package com.snippetsearcher.snippet.config

import com.snippetsearcher.snippet.websocket.InteractiveExecutionWebSocketHandler
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.web.socket.config.annotation.EnableWebSocket
import org.springframework.web.socket.config.annotation.WebSocketConfigurer
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry

@Configuration
@EnableWebSocket
@ConditionalOnProperty(name = ["app.execution.gateway.enabled"], havingValue = "true")
class InteractiveExecutionWebSocketConfiguration(
    private val handler: InteractiveExecutionWebSocketHandler,
    @Value("\${cors.allowed-origins}") allowedOrigins: String,
) : WebSocketConfigurer {
    private val origins = allowedOrigins.split(',').map(String::trim).filter(String::isNotBlank)

    init { require(origins.isNotEmpty() && origins.none { it == "*" }) }

    override fun registerWebSocketHandlers(registry: WebSocketHandlerRegistry) {
        registry.addHandler(handler, "/ws/snippets/execution").setAllowedOrigins(*origins.toTypedArray())
    }
}
