package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.dto.rules.RuleConfigRequest
import com.snippetsearcher.snippet.dto.rules.RuleConfigResponse
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.service.AnalysisRuleCatalog
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Rule catalog in the shape the UI expects (`id, name, isActive, value`). Reads and writes the
 * same per-user configuration as `/config/format` and `/config/lint`.
 */
@RestController
@RequestMapping("/config")
class AnalysisRulesController(
    private val configService: AnalysisConfigService,
    private val authenticatedUserProvider: AuthenticatedUserProvider,
) {

    @GetMapping("/format/rules")
    fun getFormatRules(
        @AuthenticationPrincipal jwt: Jwt,
    ): List<RuleConfigResponse> {
        val userId = authenticatedUserProvider.getUserId(jwt)
        return AnalysisRuleCatalog.toRuleList(
            AnalysisRuleCatalog.formatRules,
            configService.getFormatConfig(userId).rules,
        )
    }

    @PutMapping("/format/rules")
    fun updateFormatRules(
        @RequestBody rules: List<RuleConfigRequest>,
        @AuthenticationPrincipal jwt: Jwt,
    ): List<RuleConfigResponse> {
        val userId = authenticatedUserProvider.getUserId(jwt)
        val config = AnalysisRuleCatalog.toConfig(AnalysisRuleCatalog.formatRules, rules)
        val saved = configService.updateFormatConfig(userId, AnalysisConfigRequest(config))
        return AnalysisRuleCatalog.toRuleList(AnalysisRuleCatalog.formatRules, saved.rules)
    }

    @GetMapping("/lint/rules")
    fun getLintRules(
        @AuthenticationPrincipal jwt: Jwt,
    ): List<RuleConfigResponse> {
        val userId = authenticatedUserProvider.getUserId(jwt)
        return AnalysisRuleCatalog.toRuleList(
            AnalysisRuleCatalog.lintRules,
            configService.getLintConfig(userId).rules,
        )
    }

    @PutMapping("/lint/rules")
    fun updateLintRules(
        @RequestBody rules: List<RuleConfigRequest>,
        @AuthenticationPrincipal jwt: Jwt,
    ): List<RuleConfigResponse> {
        val userId = authenticatedUserProvider.getUserId(jwt)
        val config = AnalysisRuleCatalog.toConfig(AnalysisRuleCatalog.lintRules, rules)
        val saved = configService.updateLintConfig(userId, AnalysisConfigRequest(config))
        return AnalysisRuleCatalog.toRuleList(AnalysisRuleCatalog.lintRules, saved.rules)
    }
}
