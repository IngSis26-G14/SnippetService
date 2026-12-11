package com.snippetsearcher.snippet.config

import jakarta.servlet.DispatcherType
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.Customizer
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain

@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity
    ): SecurityFilterChain {

        http
            .csrf { it.disable() }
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
                    "/snippets/*"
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

                it.anyRequest().denyAll()
            }
            .oauth2ResourceServer {
                it.jwt(Customizer.withDefaults())
            }

        return http.build()
    }
}