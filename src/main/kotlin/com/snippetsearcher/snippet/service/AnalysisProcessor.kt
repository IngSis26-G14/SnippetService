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
import java.util.UUID

data class ComputedFormatting(
    val snippetId: UUID,
    val sourceRevision: UUID,
    val configSnapshot: AnalysisConfigSnapshot,
    val response: FormatResponse,
    val rulesApplied: String,
)

data class ComputedLinting(
    val snippetId: UUID,
    val sourceRevision: UUID,
    val configSnapshot: AnalysisConfigSnapshot,
    val response: LintResponse,
)

@Service
class AnalysisProcessor(
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val validator: AnalysisRulesValidator,
    private val configService: AnalysisConfigService,
    private val persistenceService: AnalysisPersistenceService,
    private val objectMapper: ObjectMapper,
) {

    // Manual formatting.
    // Preserves the existing public behavior.

    fun format(
        snippet: Snippet,
        ownerId: String,
    ): FormatResponse {

        val config = configService
            .getFormatSnapshot(ownerId)

        val computed = computeFormatting(
            snippet,
            config,
        )

        if (computed.response.success) {

            persistFormatting(computed)
        }

        return computed.response
    }

    // Manual linting.
    // Preserves the existing public behavior.

    fun lint(
        snippet: Snippet,
        ownerId: String,
    ): LintResponse {

        val config = configService
            .getLintSnapshot(ownerId)

        val computed = computeLinting(
            snippet,
            config,
        )

        if (computed.response.success) {

            persistLinting(computed)
        }

        return computed.response
    }

    // Formatting computation.
    // Does not persist an analysis result.

    fun computeFormatting(
        snippet: Snippet,
        config: AnalysisConfigSnapshot,
    ): ComputedFormatting {

        require(
            config.kind == AnalysisConfigKind.FORMAT
        ) {
            "Expected formatting configuration"
        }

        val sourceRevision =
            snippet.sourceRevision

        val effectiveRules =
            validator.effectiveFormatRules(
                snippet.version,
                config.rules,
            )

        val content =
            assetServiceClient.getAsset(
                snippet.assetKey
            )

        val result =
            printScriptServiceClient.format(
                content = content,
                version = snippet.version,
                rules = effectiveRules,
            )

        if (
            result.success &&
            result.formattedCode == null
        ) {

            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Missing formatted source code",
            )
        }

        return ComputedFormatting(
            snippetId = snippet.id,
            sourceRevision = sourceRevision,
            configSnapshot = config,
            response = result,
            rulesApplied = objectMapper
                .writeValueAsString(effectiveRules),
        )
    }

    // Linting computation.
    // Does not persist an analysis result.

    fun computeLinting(
        snippet: Snippet,
        config: AnalysisConfigSnapshot,
    ): ComputedLinting {

        require(
            config.kind == AnalysisConfigKind.LINT
        ) {
            "Expected linting configuration"
        }

        val sourceRevision =
            snippet.sourceRevision

        val effectiveRules =
            validator.effectiveLintRules(
                snippet.version,
                config.rules,
            )

        val content =
            assetServiceClient.getAsset(
                snippet.assetKey
            )

        val result =
            printScriptServiceClient.lint(
                content = content,
                version = snippet.version,
                rules = effectiveRules,
            )

        if (
            result.success &&
            result.compliant != result.violations.isEmpty()
        ) {

            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Inconsistent linting response",
            )
        }

        return ComputedLinting(
            snippetId = snippet.id,
            sourceRevision = sourceRevision,
            configSnapshot = config,
            response = result,
        )
    }

    // Persist a successful formatting result.
    // Contains no external network operations.

    fun persistFormatting(
        computed: ComputedFormatting,
    ) {

        check(computed.response.success) {
            "Cannot persist unsuccessful formatting"
        }

        val formattedCode =
            computed.response.formattedCode
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Missing formatted source code",
                )

        persistenceService.saveFormatting(
            snippetId = computed.snippetId,
            expectedRevision = computed.sourceRevision,
            formattedCode = formattedCode,
            rulesApplied = computed.rulesApplied,
            configSnapshot = computed.configSnapshot,
        )
    }

    // Persist a successful linting result.
    // Contains no external network operations.

    fun persistLinting(
        computed: ComputedLinting,
    ) {

        check(computed.response.success) {
            "Cannot persist unsuccessful linting"
        }

        persistenceService.saveLinting(
            snippetId = computed.snippetId,
            expectedRevision = computed.sourceRevision,
            violations = computed.response.violations,
            configSnapshot = computed.configSnapshot,
        )
    }
}