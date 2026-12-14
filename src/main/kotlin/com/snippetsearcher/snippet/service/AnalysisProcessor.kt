package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import com.snippetsearcher.snippet.models.Snippet
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

@Service
class AnalysisProcessor(
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val validator: AnalysisRulesValidator,
    private val configService: AnalysisConfigService,
    private val persistenceService: AnalysisPersistenceService,
    private val objectMapper: ObjectMapper,
) {

    fun format(
        snippet: Snippet,
        ownerId: String,
    ): FormatResponse {

        val config =
            configService.getFormatSnapshot(ownerId)
        val effectiveRules = validator.effectiveFormatRules(snippet.version, config.rules)

        val sourceRevision = snippet.sourceRevision

        val content =
            assetServiceClient.getAsset(snippet.assetKey)

        val result = printScriptServiceClient.format(
            content = content,
            version = snippet.version,
            rules = effectiveRules,
        )

        if (result.success) {

            val formattedCode = result.formattedCode
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Missing formatted source code",
                )

            persistenceService.saveFormatting(
                snippetId = snippet.id,
                expectedRevision = sourceRevision,
                formattedCode = formattedCode,
                rulesApplied = objectMapper.writeValueAsString(
                    effectiveRules
                ),
                configSnapshot = config,
            )
        }

        return result
    }

    fun lint(
        snippet: Snippet,
        ownerId: String,
    ): LintResponse {

        val config =
            configService.getLintSnapshot(ownerId)
        val effectiveRules = validator.effectiveLintRules(snippet.version, config.rules)

        val sourceRevision = snippet.sourceRevision

        val content =
            assetServiceClient.getAsset(snippet.assetKey)

        val result = printScriptServiceClient.lint(
            content = content,
            version = snippet.version,
            rules = effectiveRules,
        )

        if (result.success) {

            if (
                result.compliant !=
                result.violations.isEmpty()
            ) {
                throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Inconsistent linting response",
                )
            }

            persistenceService.saveLinting(
                snippetId = snippet.id,
                expectedRevision = sourceRevision,
                violations = result.violations,
                configSnapshot = config,
            )
        }

        return result
    }
}