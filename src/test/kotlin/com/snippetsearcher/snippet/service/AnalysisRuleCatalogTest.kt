package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.rules.RuleConfigRequest
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnalysisRuleCatalogTest {

    private val validator = AnalysisRulesValidator()
    private val nodes = JsonNodeFactory.instance

    private fun allActive(definitions: List<RuleDefinition>, skip: Set<String> = emptySet()) =
        definitions
            .filter { it.name !in skip }
            .map { RuleConfigRequest(it.name, it.name, true, it.defaultValue) }

    @Test
    fun `every format rule in the catalog is accepted by the validator`() {
        // Conflicting pairs cannot be active together, so skip one of each pair
        val rules = allActive(
            AnalysisRuleCatalog.formatRules,
            skip = setOf("enforce-no-spacing-around-equals", "if-brace-below-line"),
        )
        validator.validateFormat(AnalysisRuleCatalog.toConfig(AnalysisRuleCatalog.formatRules, rules))

        val others = allActive(AnalysisRuleCatalog.formatRules)
            .filter { it.name in setOf("enforce-no-spacing-around-equals", "if-brace-below-line") }
        validator.validateFormat(AnalysisRuleCatalog.toConfig(AnalysisRuleCatalog.formatRules, others))
    }

    @Test
    fun `every lint rule in the catalog is accepted by the validator`() {
        val config = AnalysisRuleCatalog.toConfig(
            AnalysisRuleCatalog.lintRules,
            allActive(AnalysisRuleCatalog.lintRules),
        )
        validator.validateLint(config)
        assertEquals(AnalysisRuleCatalog.lintRules.size, config.size)
    }

    @Test
    fun `inactive rules are omitted from the stored config`() {
        val config = AnalysisRuleCatalog.toConfig(
            AnalysisRuleCatalog.formatRules,
            listOf(
                RuleConfigRequest("enforce-spacing-around-equals", "enforce-spacing-around-equals", true),
                RuleConfigRequest("indent-inside-if", "indent-inside-if", false, 2),
            ),
        )
        assertEquals(setOf("enforce-spacing-around-equals"), config.keys)
        assertTrue(config.getValue("enforce-spacing-around-equals").asBoolean())
    }

    @Test
    fun `integer values sent as strings are converted`() {
        val config = AnalysisRuleCatalog.toConfig(
            AnalysisRuleCatalog.formatRules,
            listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, "2")),
        )
        assertEquals(2, config.getValue("indent-inside-if").asInt())
    }

    @Test
    fun `decimal values are rejected instead of truncated`() {
        listOf<Any>(4.8, 4.0, 4.8f, java.math.BigDecimal("4.5"), "4.8").forEach { value ->
            assertFailsWith<ResponseStatusException>("value $value") {
                AnalysisRuleCatalog.toConfig(
                    AnalysisRuleCatalog.formatRules,
                    listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, value)),
                )
            }
        }
    }

    @Test
    fun `numbers that do not fit in an Int are rejected`() {
        listOf<Any>(10_000_000_000L, java.math.BigInteger("99999999999999999999"), "10000000000").forEach { value ->
            assertFailsWith<ResponseStatusException>("value $value") {
                AnalysisRuleCatalog.toConfig(
                    AnalysisRuleCatalog.formatRules,
                    listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, value)),
                )
            }
        }
    }

    @Test
    fun `integers outside the allowed range are rejected by the validator`() {
        listOf(21, -1).forEach { value ->
            val config = AnalysisRuleCatalog.toConfig(
                AnalysisRuleCatalog.formatRules,
                listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, value)),
            )
            assertFailsWith<ResponseStatusException>("value $value") {
                validator.validateFormat(config)
            }
        }
    }

    @Test
    fun `whole numbers of any integral type are accepted`() {
        listOf<Any>(2, 2L, 2.toShort(), java.math.BigInteger.TWO, " 2 ").forEach { value ->
            val config = AnalysisRuleCatalog.toConfig(
                AnalysisRuleCatalog.formatRules,
                listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, value)),
            )
            assertEquals(2, config.getValue("indent-inside-if").asInt(), "value $value")
        }
    }

    @Test
    fun `unknown rules and non integer values are rejected`() {
        assertFailsWith<ResponseStatusException> {
            AnalysisRuleCatalog.toConfig(
                AnalysisRuleCatalog.lintRules,
                listOf(RuleConfigRequest("made-up", "made-up", true)),
            )
        }
        assertFailsWith<ResponseStatusException> {
            AnalysisRuleCatalog.toConfig(
                AnalysisRuleCatalog.formatRules,
                listOf(RuleConfigRequest("indent-inside-if", "indent-inside-if", true, "four")),
            )
        }
    }

    @Test
    fun `rule list shows the whole catalog with stored state and defaults`() {
        val list = AnalysisRuleCatalog.toRuleList(
            AnalysisRuleCatalog.lintRules,
            mapOf(
                "identifier_format" to nodes.stringNode("snake case"),
                "mandatory-variable-or-literal-in-println" to nodes.booleanNode(true),
            ),
        )
        assertEquals(AnalysisRuleCatalog.lintRules.map { it.name }, list.map { it.name })

        val identifier = list.single { it.name == "identifier_format" }
        assertTrue(identifier.isActive)
        assertEquals("snake case", identifier.value)

        assertTrue(list.single { it.name == "mandatory-variable-or-literal-in-println" }.isActive)
        assertFalse(list.single { it.name == "mandatory-variable-or-literal-in-readInput" }.isActive)
    }

    @Test
    fun `inactive integer rule exposes its default value`() {
        val indent = AnalysisRuleCatalog.toRuleList(AnalysisRuleCatalog.formatRules, emptyMap())
            .single { it.name == "indent-inside-if" }
        assertFalse(indent.isActive)
        assertEquals(4, indent.value)
    }
}
