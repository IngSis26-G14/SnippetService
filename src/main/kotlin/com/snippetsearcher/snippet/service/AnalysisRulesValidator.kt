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

    fun validateFormat(
        rules: Map<String, JsonNode>,
    ) {

        rules.forEach { (name, value) ->

            when (name) {

                in booleanFormatRules -> {
                    if (!value.isBoolean) {
                        invalidRule(name)
                    }
                }

                in integerFormatRules -> {
                    if (
                        !value.isIntegralNumber ||
                        !value.canConvertToInt() ||
                        value.asInt() !in 0..20
                    ) {
                        invalidRule(name)
                    }
                }

                else -> invalidRule(name)
            }
        }

        rejectConflict(
            rules,
            "enforce-spacing-around-equals",
            "enforce-no-spacing-around-equals",
        )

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