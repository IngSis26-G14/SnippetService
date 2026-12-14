package com.snippetsearcher.snippet.service

import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

@Component
class AnalysisRulesValidator {

    private val booleanFormatRules = setOf(
        "enforce-spacing-around-equals",
        "enforce-no-spacing-around-equals",
        "enforce-spacing-after-colon-in-declaration",
        "enforce-spacing-before-colon-in-declaration",
        "mandatory-single-space-separation",
        "mandatory-space-surrounding-operations",
        "mandatory-line-break-after-statement",
        "if-brace-same-line",
        "if-brace-below-line",
    )

    private val integerFormatRules = setOf(
        "line-breaks-before-println",
        "line-breaks-after-println",
        "indent-inside-if",
    )

    private val booleanLintRules = setOf(
        "mandatory-variable-or-literal-in-println",
        "mandatory-variable-or-literal-in-readInput",
        "enforce-spacing-around-equals",
    )

    private val format11 = setOf("if-brace-same-line", "if-brace-below-line", "indent-inside-if")
    private val lint11 = setOf("mandatory-variable-or-literal-in-readInput")
    private val mandatory = setOf("mandatory-single-space-separation", "mandatory-space-surrounding-operations",
        "mandatory-line-break-after-statement", "if-brace-same-line")

    fun effectiveFormatRules(version: String, rules: Map<String, JsonNode>) =
        selectRules(version, rules, format11).also(::validateFormat)

    fun effectiveLintRules(version: String, rules: Map<String, JsonNode>) =
        selectRules(version, rules, lint11).also(::validateLint)

    private fun selectRules(version: String, rules: Map<String, JsonNode>, exclusive: Set<String>) =
        when (version) {
            "1.0" -> rules - exclusive
            "1.1" -> rules.toMap()
            else -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported PrintScript version: $version")
        }

    fun validateFormat(
        rules: Map<String, JsonNode>,
    ) {

        rules.forEach { (name, value) ->

            when (name) {

                in booleanFormatRules -> {
                    if (name in mandatory && value.isBoolean && !value.asBoolean()) {
                        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Cannot disable mandatory rule: $name")
                    }
                    if (!value.isBoolean) {
                        invalidRule(name)
                    }
                }

                in integerFormatRules -> {
                    if (
                        !value.isIntegralNumber ||
                        !value.canConvertToInt() ||
                        value.asInt() !in 0..20 ||
                        (name != "indent-inside-if" && value.asInt() > 2)
                    ) {
                        invalidRule(name)
                    }
                }

                else -> invalidRule(name)
            }
        }

        val around = rules["enforce-spacing-around-equals"]
        if (around != null && around == rules["enforce-no-spacing-around-equals"]) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Equals-spacing rules must be complementary")
        }

        rejectConflict(
            rules,
            "if-brace-same-line",
            "if-brace-below-line",
        )
    }

    fun validateLint(
        rules: Map<String, JsonNode>,
    ) {

        rules.forEach { (name, value) ->

            when (name) {

                in booleanLintRules -> {
                    if (!value.isBoolean) {
                        invalidRule(name)
                    }
                }

                "identifier_format" -> {
                    if (
                        !value.isTextual ||
                        value.asString() !in setOf(
                            "camel case",
                            "snake case",
                        )
                    ) {
                        invalidRule(name)
                    }
                }

                else -> invalidRule(name)
            }
        }
    }

    private fun rejectConflict(
        rules: Map<String, JsonNode>,
        first: String,
        second: String,
    ) {

        if (
            rules[first]?.asBoolean() == true &&
            rules[second]?.asBoolean() == true
        ) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Conflicting rules: $first and $second"
            )
        }
    }

    private fun invalidRule(
        name: String,
    ): Nothing {

        throw ResponseStatusException(
            HttpStatus.BAD_REQUEST,
            "Unsupported rule or invalid value: $name"
        )
    }
}