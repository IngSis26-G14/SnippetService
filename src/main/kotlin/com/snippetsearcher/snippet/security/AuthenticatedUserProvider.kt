package com.snippetsearcher.snippet.security

import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
class AuthenticatedUserProvider(
    @Value("\${auth0.claims-namespace}")
    private val claimsNamespace: String
) {

    fun getUserId(jwt: Jwt): String {

        val isHumanUser =
            jwt.claims["$claimsNamespace/user"] == true

        if (!isHumanUser) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Human user authentication required"
            )
        }

        val userId = jwt.subject

        if (userId.isNullOrBlank()) {
            throw ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Invalid user identity"
            )
        }

        return userId
    }
}