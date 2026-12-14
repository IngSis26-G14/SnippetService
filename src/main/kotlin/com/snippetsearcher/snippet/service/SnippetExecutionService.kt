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

data class RevisionedExecution(
    val sourceRevision: UUID,
    val response: ExecutionResponse,
)

@Service
class SnippetExecutionService(
    private val authServiceClient: AuthServiceClient,
    private val snippetRepository: SnippetRepository,
    private val assetServiceClient: AssetServiceClient,
    private val lifecycle: OwnershipLifecycle,
    private val printScriptServiceClient: PrintScriptServiceClient,
) {

    // Preserve the existing public execution contract.

    fun executeSnippet(
        snippetId: UUID,
        inputs: List<String>,
        jwt: Jwt,
    ): ExecutionResponse {

        return executeWithRevision(
            snippetId,
            inputs,
            jwt,
        ).response
    }

    // Execute a specific source snapshot and return its revision.

    fun executeWithRevision(
        snippetId: UUID,
        inputs: List<String>,
        jwt: Jwt,
    ): RevisionedExecution {

        lifecycle.requireActive(snippetId)

        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.canRead) {

            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "You do not have permission to execute this snippet",
            )
        }

        val snippet = snippetRepository
            .findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found",
            )

        val sourceRevision = snippet.sourceRevision

        val content = assetServiceClient.getAsset(
            snippet.assetKey,
        )

        val execution = printScriptServiceClient.execute(
            content = content,
            version = snippet.version,
            inputs = inputs,
        )

        return RevisionedExecution(
            sourceRevision = sourceRevision,
            response = execution,
        )
    }
}