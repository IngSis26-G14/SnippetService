package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.models.FormatConfig
import com.snippetsearcher.snippet.models.LintConfig
import com.snippetsearcher.snippet.repository.FormatConfigRepository
import com.snippetsearcher.snippet.repository.LintConfigRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Service
class AnalysisConfigService(
    private val formatConfigRepository: FormatConfigRepository,
    private val lintConfigRepository: LintConfigRepository,
    private val objectMapper: ObjectMapper,
    private val rulesValidator: AnalysisRulesValidator,
) {

    @Transactional(readOnly = true)
    fun getFormatConfig(
        userId: String,
    ): AnalysisConfigRequest {

        val config =
            formatConfigRepository.findByUserId(userId)

        return AnalysisConfigRequest(
            rules = deserialize(config?.config)
        )
    }

    @Transactional(readOnly = true)
    fun getLintConfig(
        userId: String,
    ): AnalysisConfigRequest {

        val config =
            lintConfigRepository.findByUserId(userId)

        return AnalysisConfigRequest(
            rules = deserialize(config?.config)
        )
    }

    @Transactional
    fun updateFormatConfig(
        userId: String,
        request: AnalysisConfigRequest,
    ): AnalysisConfigRequest {

        rulesValidator.validateFormat(request.rules)

        val json = objectMapper.writeValueAsString(
            request.rules
        )

        val existing =
            formatConfigRepository.findByUserId(userId)

        if (existing == null) {

            formatConfigRepository.save(
                FormatConfig(
                    userId = userId,
                    config = json,
                )
            )

        } else {

            existing.config = json
        }

        return request
    }

    @Transactional
    fun updateLintConfig(
        userId: String,
        request: AnalysisConfigRequest,
    ): AnalysisConfigRequest {

        rulesValidator.validateLint(request.rules)

        val json = objectMapper.writeValueAsString(
            request.rules
        )

        val existing =
            lintConfigRepository.findByUserId(userId)

        if (existing == null) {

            lintConfigRepository.save(
                LintConfig(
                    userId = userId,
                    config = json,
                )
            )

        } else {

            existing.config = json
        }

        return request
    }

    private fun deserialize(
        config: String?,
    ): Map<String, JsonNode> {

        if (config == null) {
            return emptyMap()
        }

        return objectMapper.readValue(
            config,
            object : TypeReference<
                    Map<String, JsonNode>
                    >() {}
        )
    }
}