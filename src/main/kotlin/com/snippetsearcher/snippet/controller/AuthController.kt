package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import com.snippetsearcher.snippet.dto.snippets.ValidateTokenResponse
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/auth")
class AuthController(
    private val authenticatedUserProvider: AuthenticatedUserProvider,
    private val authServiceClient: AuthServiceClient,
    private val lifecycle: com.snippetsearcher.snippet.service.OwnershipLifecycle,
) {

    @GetMapping("/me")
    fun currentUser(
        @AuthenticationPrincipal jwt: Jwt,
    ): Map<String, String> {
        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return mapOf("userId" to userId)
    }

    @GetMapping("/validate")
    fun validateUser(
        @AuthenticationPrincipal jwt: Jwt,
    ): ValidateTokenResponse {
        return authServiceClient.validateUser(jwt)
    }

    @GetMapping("/permissions")
    fun getAccessibleSnippets(
        @AuthenticationPrincipal jwt: Jwt,
    ): List<SnippetPermissionInformation> {
        return authServiceClient.getAccessibleSnippets(jwt).filter { permission ->
            lifecycle.get(permission.snippetId)?.let {
                it.state == "ACTIVE" && it.owner == permission.ownerId
            } == true
        }
    }

    @GetMapping("/permissions/{snippetId}")
    fun getPermission(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable snippetId: UUID,
    ): PermissionCheckResponse {
        lifecycle.requireActive(snippetId)
        return authServiceClient.getPermission(snippetId, jwt)
    }
}
