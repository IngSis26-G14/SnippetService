package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

data class InteractiveSource(val content: String, val version: String, val revision: UUID, val userId: String)

@Service
class InteractiveExecutionGatewayService(
    private val decoder: JwtDecoder,
    private val users: AuthenticatedUserProvider,
    private val lifecycle: OwnershipLifecycle,
    private val permissions: AuthServiceClient,
    private val snippets: SnippetRepository,
    private val assets: AssetServiceClient,
) {
    fun authorizeAndLoad(accessToken: String, snippetId: UUID, stillConnected: () -> Boolean): Pair<Jwt, InteractiveSource> {
        val jwt = decoder.decode(accessToken)
        val expiry = jwt.expiresAt ?: throw IllegalArgumentException("Missing token expiration")
        fun requireLiveRequest() {
            if (!stillConnected()) throw IllegalStateException("Browser disconnected")
            if (!expiry.isAfter(Instant.now())) throw IllegalArgumentException("Authentication expired")
        }
        requireLiveRequest()
        val userId = users.getUserId(jwt)
        lifecycle.requireActive(snippetId)
        requireLiveRequest()
        if (!permissions.getPermission(snippetId, jwt).canRead) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "READ permission required")
        }
        requireLiveRequest()
        val snippet = snippets.findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Snippet unavailable")
        requireLiveRequest()
        val content = assets.getAsset(snippet.assetKey)
        requireLiveRequest()
        return jwt to InteractiveSource(content, snippet.version, snippet.sourceRevision, userId)
    }
}
