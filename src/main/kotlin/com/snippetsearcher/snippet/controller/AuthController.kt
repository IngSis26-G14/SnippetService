package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/auth")
class AuthController(
    private val authenticatedUserProvider:
    AuthenticatedUserProvider
) {

    @GetMapping("/me")
    fun currentUser(
        @AuthenticationPrincipal jwt: Jwt
    ): Map<String, String> {

        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return mapOf("userId" to userId)
    }
}