package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.FormatPreviewRequest
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.service.AnalysisRulesValidator
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Formats arbitrary code with the caller's format rules without storing anything. Used by the
 * editor's "format" button, which works on unsaved content. `POST /snippets/{id}/format` still
 * formats the stored source.
 */
@RestController
@RequestMapping("/format")
class FormatPreviewController(
    private val validator: AnalysisRulesValidator,
    private val configService: AnalysisConfigService,
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val authenticatedUserProvider: AuthenticatedUserProvider,
) {

    @PostMapping
    fun formatContent(
        @Valid @RequestBody request: FormatPreviewRequest,
        @AuthenticationPrincipal jwt: Jwt,
    ): FormatResponse {
        val userId = authenticatedUserProvider.getUserId(jwt)
        return printScriptServiceClient.format(
            content = request.content,
            version = request.version,
            rules = validator.effectiveFormatRules(request.version, configService.getFormatConfig(userId).rules),
        )
    }
}
