package com.snippetsearcher.snippet.config

import jakarta.servlet.DispatcherType
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity
    ): SecurityFilterChain {

        http
            .csrf { it.disable() }
            // Answers CORS preflights before authentication (otherwise OPTIONS gets 401)
            .cors { }
            .sessionManagement {
                it.sessionCreationPolicy(
                    SessionCreationPolicy.STATELESS
                )
            }
            .authorizeHttpRequests {

                it.dispatcherTypeMatchers(
                    DispatcherType.ERROR
                ).permitAll()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/",
                    "/actuator/health"
                ).permitAll()

                // Browser WebSockets authenticate with a verified JWT in the first message.
                it.requestMatchers(HttpMethod.GET, "/ws/snippets/execution").permitAll()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/auth/me",
                    "/auth/validate",
                    "/auth/permissions",
                    "/auth/permissions/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/snippets"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/snippets",
                    "/snippets/*",
                    "/snippets/*/status"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.PUT,
                    "/snippets/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.DELETE,
                    "/snippets/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/users",
                    "/snippets/*/users"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/snippets/*/share"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.DELETE,
                    "/snippets/*/users/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/snippets/*/share",
                    "/snippets/*/execute"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/snippets/*/tests",
                    "/snippets/*/tests/*/execute"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/snippets/*/tests",
                    "/snippets/*/tests/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.PUT,
                    "/snippets/*/tests/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.DELETE,
                    "/snippets/*/tests/*"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.GET,
                    "/config/format",
                    "/config/lint",
                    "/snippets/*/lint",
                    "/snippets/*/download"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.PUT,
                    "/config/format",
                    "/config/lint"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/snippets/*/format",
                    "/snippets/*/lint"
                ).authenticated()

                // Support for the university UI (printscript-ui)
                it.requestMatchers(
                    HttpMethod.GET,
                    "/file-types",
                    "/config/format/rules",
                    "/config/lint/rules"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.PUT,
                    "/config/format/rules",
                    "/config/lint/rules"
                ).authenticated()

                it.requestMatchers(
                    HttpMethod.POST,
                    "/format"
                ).authenticated()

                it.anyRequest().denyAll()
            }
            .oauth2ResourceServer {
                it.jwt(Customizer.withDefaults())
            }

        return http.build()
    }

    @Bean
    fun corsConfigurationSource(
        @Value("\${cors.allowed-origins}") origins: String,
    ): CorsConfigurationSource {

        val config = CorsConfiguration()
        config.allowedOrigins = origins.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        require(config.allowedOrigins?.none { it == "*" } != false) {
            "Wildcard CORS origin is not allowed"
        }
        config.allowedMethods = listOf("GET", "POST", "PUT", "DELETE", "OPTIONS")
        config.allowedHeaders = listOf("Authorization", "Content-Type")
        config.exposedHeaders = listOf("Content-Disposition")
        config.allowCredentials = false

        return UrlBasedCorsConfigurationSource().apply {
            registerCorsConfiguration("/**", config)
        }
    }
}
