package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Service
class SnippetExecutionService(
    private val authServiceClient: AuthServiceClient,
    private val snippetRepository: SnippetRepository,
    private val assetServiceClient: AssetServiceClient,
    private val lifecycle: com.snippetsearcher.snippet.service.OwnershipLifecycle,
    private val printScriptServiceClient: PrintScriptServiceClient,
) {

    fun executeSnippet(
        snippetId: UUID,
        inputs: List<String>,
        jwt: Jwt,
    ): ExecutionResponse {

        // 1. Verify READ permission
        lifecycle.requireActive(snippetId)
        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.canRead) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "You do not have permission to execute this snippet"
            )
        }

        // 2. Retrieve snippet metadata
        val snippet = snippetRepository
            .findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )

        // 3. Retrieve stored source code
        val content = assetServiceClient.getAsset(
            snippet.assetKey
        )

        // 4. Execute the program
        return printScriptServiceClient.execute(
            content = content,
            version = snippet.version,
            inputs = inputs,
        )
    }
}