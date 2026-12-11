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
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val snippetRepository: SnippetRepository,
    private val configService: AnalysisConfigService,
    private val persistenceService: AnalysisPersistenceService,
    private val authenticatedUserProvider: AuthenticatedUserProvider,
    private val logService: LogService,
    private val objectMapper: ObjectMapper,
) {

    fun formatSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): FormatResponse {

        // 1. Verify ownership
        val snippet = requireAccess(
            snippetId,
            jwt,
            ownerRequired = true,
        )

        // 2. Retrieve the owner's rules
        val userId =
            authenticatedUserProvider.getUserId(jwt)

        val config =
            configService.getFormatConfig(userId)

        // 3. Retrieve original source code
        val content =
            assetServiceClient.getAsset(snippetId)

        // 4. Format source code
        val result = printScriptServiceClient.format(
            content = content,
            version = snippet.version,
            rules = config.rules,
        )

        // 5. Persist successful formatting
        if (result.success) {

            val formattedCode = result.formattedCode
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Missing formatted source code"
                )

            persistenceService.saveFormatting(
                snippetId = snippetId,
                expectedUpdatedAt = snippet.updatedAt,
                formattedCode = formattedCode,
                rulesApplied =
                    objectMapper.writeValueAsString(
                        config.rules
                    ),
            )
        }

        return result
    }

    fun lintSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): LintResponse {

        // 1. Verify ownership
        val snippet = requireAccess(
            snippetId,
            jwt,
            ownerRequired = true,
        )

        // 2. Retrieve the owner's rules
        val userId =
            authenticatedUserProvider.getUserId(jwt)

        val config =
            configService.getLintConfig(userId)

        // 3. Retrieve original source code
        val content =
            assetServiceClient.getAsset(snippetId)

        // 4. Analyze source code
        val result = printScriptServiceClient.lint(
            content = content,
            version = snippet.version,
            rules = config.rules,
        )

        // 5. Persist completed analysis
        if (result.success) {

            if (
                result.compliant !=
                result.violations.isEmpty()
            ) {
                throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Inconsistent linting response"
                )
            }

            persistenceService.saveLinting(
                snippetId = snippetId,
                expectedUpdatedAt = snippet.updatedAt,
                violations = result.violations,
            )
        }

        return result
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

        requireAccess(snippetId, jwt)

        return when (variant) {

            "original" -> {

                assetServiceClient.getAsset(snippetId)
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