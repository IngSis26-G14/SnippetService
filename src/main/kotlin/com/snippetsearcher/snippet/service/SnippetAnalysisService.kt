package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.log.LintStatus
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@Service
class SnippetAnalysisService(
    private val authServiceClient: AuthServiceClient,
    private val assetServiceClient: AssetServiceClient,
    private val snippetRepository: SnippetRepository,
    private val authenticatedUserProvider: AuthenticatedUserProvider,
    private val logService: LogService,
    private val analysisProcessor: AnalysisProcessor,
){

    fun formatSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): FormatResponse {

        val snippet = requireAccess(
            snippetId,
            jwt,
            ownerRequired = true,
        )

        val ownerId =
            authenticatedUserProvider.getUserId(jwt)

        return analysisProcessor.format(
            snippet,
            ownerId,
        )
    }

    fun lintSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): LintResponse {

        val snippet = requireAccess(
            snippetId,
            jwt,
            ownerRequired = true,
        )

        val ownerId =
            authenticatedUserProvider.getUserId(jwt)

        return analysisProcessor.lint(
            snippet,
            ownerId,
        )
    }

    fun getLintStatus(
        snippetId: UUID,
        jwt: Jwt,
    ): LintStatus {

        requireAccess(snippetId, jwt)

        return logService.getLatestLintStatus(
            snippetId
        )
    }

    fun downloadSnippet(
        snippetId: UUID,
        variant: String,
        jwt: Jwt,
    ): String {

        val snippet = requireAccess(snippetId, jwt)

        return when (variant) {

            "original" -> {

                assetServiceClient.getAsset(snippet.assetKey)
            }

            "formatted" -> {

                logService.getFormattedVersion(
                    snippetId
                ) ?: throw ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Formatted version not available"
                )
            }

            else -> throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid download variant"
            )
        }
    }

    private fun requireAccess(
        snippetId: UUID,
        jwt: Jwt,
        ownerRequired: Boolean = false,
    ): Snippet {

        val permission =
            authServiceClient.getPermission(
                snippetId,
                jwt,
            )

        val allowed = if (ownerRequired) {
            permission.isOwner
        } else {
            permission.canRead
        }

        if (!allowed) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Insufficient snippet permissions"
            )
        }

        return snippetRepository
            .findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )
    }
}