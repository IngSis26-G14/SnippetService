package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.log.LintStatus
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import com.snippetsearcher.snippet.service.SnippetAnalysisService
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.*
import java.nio.charset.StandardCharsets
import java.util.UUID

@RestController
@RequestMapping("/snippets/{snippetId}")
class SnippetAnalysisController(
    private val analysisService: SnippetAnalysisService,
) {

    @PostMapping("/format")
    fun formatSnippet(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): FormatResponse {

        return analysisService.formatSnippet(
            snippetId,
            jwt,
        )
    }

    @PostMapping("/lint")
    fun lintSnippet(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): LintResponse {

        return analysisService.lintSnippet(
            snippetId,
            jwt,
        )
    }

    @GetMapping("/lint")
    fun getLintStatus(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): LintStatus {

        return analysisService.getLintStatus(
            snippetId,
            jwt,
        )
    }

    @GetMapping("/download")
    fun downloadSnippet(
        @PathVariable snippetId: UUID,

        @RequestParam(defaultValue = "original")
        variant: String,

        @AuthenticationPrincipal jwt: Jwt,
    ): ResponseEntity<ByteArray> {

        val content =
            analysisService.downloadSnippet(
                snippetId,
                variant,
                jwt,
            )

        val filename = "$snippetId-$variant.ps"

        return ResponseEntity.ok()
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"$filename\"",
            )
            .contentType(
                MediaType.APPLICATION_OCTET_STREAM
            )
            .body(
                content.toByteArray(
                    StandardCharsets.UTF_8
                )
            )
    }
}