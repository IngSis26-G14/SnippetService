package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.Created
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.exception.SnippetValidationException
import com.snippetsearcher.snippet.extension.created
import com.snippetsearcher.snippet.extension.toSnippet
import com.snippetsearcher.snippet.repository.LanguageRepository
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Service
class SnippetService(
    private val snippetRepository: SnippetRepository,
    private val languageRepository: LanguageRepository,
    private val authServiceClient: AuthServiceClient,
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
) {

    private val logger = LoggerFactory.getLogger(
        SnippetService::class.java
    )

    fun createSnippet(
        request: SnippetCreateRequest,
        jwt: Jwt,
    ): Created {

        // 1. Validate and provision the authenticated user
        authServiceClient.validateUser(jwt)

        // 2. Retrieve the supported language
        val language = languageRepository
            .findByName(request.languageName)
            ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Unsupported programming language"
            )

        // 3. Validate the source code
        val validation = printScriptServiceClient.validate(
            content = request.code,
            version = request.version,
        )

        if (!validation.valid) {
            throw SnippetValidationException(
                "Invalid PrintScript source code",
                validation.errors,
            )
        }

        // 4. Generate a unique identifier
        val snippetId = UUID.randomUUID()

        // 5. Build the snippet entity
        val codeUrl = "/v1/asset/snippets/" +
                assetServiceClient.assetKey(snippetId)

        val snippet = request.toSnippet(
            language = language,
            codeUrl = codeUrl,
            snippetId = snippetId,
        )

        // 6. Store the source code
        assetServiceClient.storeAsset(
            snippetId,
            request.code,
        )

        // 7. Persist snippet metadata
        val savedSnippet = try {

            snippetRepository.saveAndFlush(snippet)

        } catch (ex: Exception) {

            runCatching {
                assetServiceClient.deleteAsset(snippetId)
            }.onFailure {
                logger.error(
                    "Failed to clean up asset for snippet {}",
                    snippetId,
                    it,
                )
            }

            throw ex
        }

        // 8. Register ownership
        try {

            authServiceClient.registerSnippet(
                snippetId,
                jwt,
            )

        } catch (ex: Exception) {

            logger.error(
                "Ownership registration failed for snippet {}. " +
                        "Reconciliation may be required.",
                snippetId,
                ex,
            )

            throw ex
        }

        // 9. Return the created identifier
        return savedSnippet.created()
    }
}