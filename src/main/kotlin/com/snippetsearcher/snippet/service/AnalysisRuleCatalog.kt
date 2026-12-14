package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.rules.RuleConfigRequest
import com.snippetsearcher.snippet.dto.rules.RuleConfigResponse
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import java.math.BigInteger
import tools.jackson.databind.node.JsonNodeFactory

enum class RuleKind { BOOLEAN, INTEGER, OPTION }

data class RuleDefinition(
    val name: String,
    val kind: RuleKind,
    val defaultValue: Any? = null,
)

/**
 * Every rule the UI can show, so the rules screen can list them all (not only the ones a user
 * already configured). Translates between the UI shape (`id, name, isActive, value`) and the
 * stored configuration map validated by [AnalysisRulesValidator].
 *
 * Mapping:
 * - BOOLEAN: active -> `true`, inactive -> omitted.
 * - INTEGER / OPTION: active -> stored value, inactive -> omitted.
 */
object AnalysisRuleCatalog {

    val formatRules = listOf(
        RuleDefinition("enforce-spacing-around-equals", RuleKind.BOOLEAN),
        RuleDefinition("enforce-no-spacing-around-equals", RuleKind.BOOLEAN),
        RuleDefinition("enforce-spacing-after-colon-in-declaration", RuleKind.BOOLEAN),
        RuleDefinition("enforce-spacing-before-colon-in-declaration", RuleKind.BOOLEAN),
        RuleDefinition("mandatory-single-space-separation", RuleKind.BOOLEAN),
        RuleDefinition("mandatory-space-surrounding-operations", RuleKind.BOOLEAN),
        RuleDefinition("mandatory-line-break-after-statement", RuleKind.BOOLEAN),
        RuleDefinition("if-brace-same-line", RuleKind.BOOLEAN),
        RuleDefinition("if-brace-below-line", RuleKind.BOOLEAN),
        RuleDefinition("line-breaks-before-println", RuleKind.INTEGER, 0),
        RuleDefinition("line-breaks-after-println", RuleKind.INTEGER, 0),
        RuleDefinition("indent-inside-if", RuleKind.INTEGER, 4),
    )

    val lintRules = listOf(
        RuleDefinition("identifier_format", RuleKind.OPTION, "camel case"),
        RuleDefinition("mandatory-variable-or-literal-in-println", RuleKind.BOOLEAN),
        RuleDefinition("mandatory-variable-or-literal-in-readInput", RuleKind.BOOLEAN),
        RuleDefinition("enforce-spacing-around-equals", RuleKind.BOOLEAN),
    )

    private val nodes = JsonNodeFactory.instance

    fun toRuleList(
        definitions: List<RuleDefinition>,
        config: Map<String, JsonNode>,
    ): List<RuleConfigResponse> =
        definitions.map { definition ->
            val stored = config[definition.name]
            when (definition.kind) {
                RuleKind.BOOLEAN -> RuleConfigResponse(
                    id = definition.name,
                    name = definition.name,
                    isActive = stored?.asBoolean() == true,
                    value = null,
                )
                RuleKind.INTEGER -> RuleConfigResponse(
                    id = definition.name,
                    name = definition.name,
                    isActive = stored != null,
                    value = stored?.asInt() ?: definition.defaultValue,
                )
                RuleKind.OPTION -> RuleConfigResponse(
                    id = definition.name,
                    name = definition.name,
                    isActive = stored != null,
                    value = stored?.asString() ?: definition.defaultValue,
                )
            }
        }

    fun toConfig(
        definitions: List<RuleDefinition>,
        rules: List<RuleConfigRequest>,
    ): Map<String, JsonNode> {
        val byName = definitions.associateBy { it.name }
        val config = linkedMapOf<String, JsonNode>()

        rules.filter { it.isActive }.forEach { rule ->
            val definition = byName[rule.name]
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Unsupported rule: ${rule.name}",
                )
            config[rule.name] = when (definition.kind) {
                RuleKind.BOOLEAN -> nodes.booleanNode(true)
                RuleKind.INTEGER -> nodes.numberNode(toInt(rule))
                RuleKind.OPTION -> nodes.stringNode(
                    rule.value?.toString() ?: definition.defaultValue.toString()
                )
            }
        }
        return config
    }

    /**
     * Accepts only whole numbers that fit in an Int (JSON integers or numeric strings). Decimals
     * such as 4.8 are rejected instead of truncated. [AnalysisRulesValidator] then accepts
     * 0..2 for println line breaks and 0..20 for indentation.
     */
    private fun toInt(rule: RuleConfigRequest): Int {
        val whole: Long? = when (val value = rule.value) {
            is Int -> value.toLong()
            is Long -> value
            is Short -> value.toLong()
            is Byte -> value.toLong()
            is BigInteger -> if (value.bitLength() < Long.SIZE_BITS) value.toLong() else null
            is String -> value.trim().toLongOrNull()
            else -> null // Double, Float, BigDecimal, Boolean, null...
        }
        if (whole == null || whole !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Rule ${rule.name} requires an integer value",
            )
        }
        return whole.toInt()
    }
}
