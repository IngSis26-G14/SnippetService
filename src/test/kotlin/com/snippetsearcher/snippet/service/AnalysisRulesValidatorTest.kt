package com.snippetsearcher.snippet.service

import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.test.*

class AnalysisRulesValidatorTest {
    private val validator = AnalysisRulesValidator()
    private val nodes = JsonNodeFactory.instance

    private fun badRequest(block: () -> Unit) {
        assertEquals(400, assertFailsWith<ResponseStatusException>(block = block).statusCode.value())
    }

    @Test fun versionSelection() {
        val shared = mapOf("mandatory-single-space-separation" to nodes.booleanNode(true))
        val full = shared + mapOf("if-brace-same-line" to nodes.booleanNode(true),
            "if-brace-below-line" to nodes.booleanNode(false), "indent-inside-if" to nodes.numberNode(2))
        val original = full.toMap()
        assertEquals(shared, validator.effectiveFormatRules("1.0", full))
        assertEquals(original, validator.effectiveFormatRules("1.1", full))
        assertEquals(original, full)
        val lint = mapOf("mandatory-variable-or-literal-in-readInput" to nodes.booleanNode(true))
        assertTrue(validator.effectiveLintRules("1.0", lint).isEmpty())
        assertEquals(lint, validator.effectiveLintRules("1.1", lint))
        badRequest { validator.effectiveLintRules("2", lint) }
        badRequest { validator.effectiveFormatRules("2", full) }
    }

    @Test fun integerBoundaries() {
        for (name in listOf("line-breaks-before-println", "line-breaks-after-println")) {
            for (value in listOf(0, 2)) validator.validateFormat(mapOf(name to nodes.numberNode(value)))
            for (value in listOf(-1, 3)) {
                badRequest { validator.validateFormat(mapOf(name to nodes.numberNode(value))) }
            }
        }
        for (value in listOf(0, 20)) validator.validateFormat(
            mapOf("indent-inside-if" to nodes.numberNode(value))
        )
        for (value in listOf(-1, 21)) {
            badRequest { validator.validateFormat(mapOf("indent-inside-if" to nodes.numberNode(value))) }
        }
    }

    @Test fun mandatoryAndComplementaryRules() {
        assertTrue(validator.effectiveFormatRules("1.1", emptyMap()).isEmpty())
        for (name in listOf("mandatory-single-space-separation", "mandatory-space-surrounding-operations",
            "mandatory-line-break-after-statement", "if-brace-same-line")) {
            badRequest { validator.validateFormat(mapOf(name to nodes.booleanNode(false))) }
        }
        for (around in listOf(true, false)) {
            val rule = mapOf("enforce-spacing-around-equals" to nodes.booleanNode(around))
            badRequest { validator.validateFormat(rule + ("enforce-no-spacing-around-equals" to nodes.booleanNode(around))) }
            validator.validateFormat(rule + ("enforce-no-spacing-around-equals" to nodes.booleanNode(!around)))
        }
    }
}
