package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.models.FormatConfig
import com.snippetsearcher.snippet.models.LintConfig
import com.snippetsearcher.snippet.repository.FormatConfigRepository
import com.snippetsearcher.snippet.repository.LintConfigRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@Service
class AnalysisConfigService(
    private val formatConfigRepository: FormatConfigRepository,
    private val lintConfigRepository: LintConfigRepository,
    private val objectMapper: ObjectMapper,
    private val rulesValidator: AnalysisRulesValidator,
    private val producer: AnalysisEventProducer,
) {

    // Existing HTTP operations

    @Transactional(readOnly = true)
    fun getFormatConfig(
        userId: String,
    ): AnalysisConfigRequest {

        val config =
            formatConfigRepository.findByUserId(userId)

        return AnalysisConfigRequest(
            rules = deserialize(config?.config),
        )
    }

    @Transactional(readOnly = true)
    fun getLintConfig(
        userId: String,
    ): AnalysisConfigRequest {

        val config =
            lintConfigRepository.findByUserId(userId)

        return AnalysisConfigRequest(
            rules = deserialize(config?.config),
        )
    }

    @Transactional
    fun updateFormatConfig(
        userId: String,
        request: AnalysisConfigRequest,
    ): AnalysisConfigRequest {

        rulesValidator.validateFormat(request.rules)

        val config = lockFormatConfig(userId)

        if (deserialize(config.config) != request.rules) {

            config.config =
                objectMapper.writeValueAsString(request.rules)

            config.revision = UUID.randomUUID()

            producer.enqueueConfigChange(
                ownerId = userId,
                type = AnalysisEventType.FORMAT,
                configRevision = config.revision,
            )
        }

        return request
    }

    @Transactional
    fun updateLintConfig(
        userId: String,
        request: AnalysisConfigRequest,
    ): AnalysisConfigRequest {

        rulesValidator.validateLint(request.rules)

        val config = lockLintConfig(userId)

        if (deserialize(config.config) != request.rules) {

            config.config =
                objectMapper.writeValueAsString(request.rules)

            config.revision = UUID.randomUUID()

            producer.enqueueConfigChange(
                ownerId = userId,
                type = AnalysisEventType.LINT,
                configRevision = config.revision,
            )
        }

        return request
    }

    // Lock both configurations before lifecycle and snippet writes.
    // Always use FORMAT -> LINT ordering.

    @Transactional(propagation = Propagation.MANDATORY)
    fun lockProducerRevisions(
        ownerId: String,
    ): ProducerRevisions? {

        if (!producer.enabled) return null

        val format = lockFormatConfig(ownerId)
        val lint = lockLintConfig(ownerId)

        return ProducerRevisions(
            formatRevision = format.revision,
            lintRevision = lint.revision,
        )
    }

    // Configuration snapshots

    @Transactional
    fun getFormatSnapshot(
        ownerId: String,
    ): AnalysisConfigSnapshot {

        val config = lockFormatConfig(ownerId)

        return AnalysisConfigSnapshot(
            ownerId = ownerId,
            kind = AnalysisConfigKind.FORMAT,
            revision = config.revision,
            rules = deserialize(config.config),
        )
    }

    @Transactional
    fun getLintSnapshot(
        ownerId: String,
    ): AnalysisConfigSnapshot {

        val config = lockLintConfig(ownerId)

        return AnalysisConfigSnapshot(
            ownerId = ownerId,
            kind = AnalysisConfigKind.LINT,
            revision = config.revision,
            rules = deserialize(config.config),
        )
    }

    // Final revision verification

    @Transactional(propagation = Propagation.MANDATORY)
    fun requireCurrent(
        snapshot: AnalysisConfigSnapshot,
    ) {

        val currentRevision = when (snapshot.kind) {

            AnalysisConfigKind.FORMAT ->
                formatConfigRepository
                    .findLockedByUserId(snapshot.ownerId)
                    ?.revision

            AnalysisConfigKind.LINT ->
                lintConfigRepository
                    .findLockedByUserId(snapshot.ownerId)
                    ?.revision
        }

        if (currentRevision != snapshot.revision) {

            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Analysis configuration changed during processing",
            )
        }
    }

    // Concurrent-safe configuration initialization

    private fun lockFormatConfig(
        userId: String,
    ): FormatConfig {

        formatConfigRepository.insertDefaultIfAbsent(
            id = UUID.randomUUID(),
            userId = userId,
        )

        return checkNotNull(
            formatConfigRepository.findLockedByUserId(userId)
        ) {
            "Format configuration could not be initialized"
        }
    }

    private fun lockLintConfig(
        userId: String,
    ): LintConfig {

        lintConfigRepository.insertDefaultIfAbsent(
            id = UUID.randomUUID(),
            userId = userId,
        )

        return checkNotNull(
            lintConfigRepository.findLockedByUserId(userId)
        ) {
            "Lint configuration could not be initialized"
        }
    }

    // JSON deserialization

    private fun deserialize(
        config: String?,
    ): Map<String, JsonNode> {

        if (config == null) {
            return emptyMap()
        }

        return objectMapper.readValue(
            config,
            object : TypeReference<Map<String, JsonNode>>() {},
        )
    }
}