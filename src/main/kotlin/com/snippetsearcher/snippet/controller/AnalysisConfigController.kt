package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import com.snippetsearcher.snippet.service.AnalysisConfigService
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/config")
class AnalysisConfigController(
    private val configService: AnalysisConfigService,
    private val authenticatedUserProvider: AuthenticatedUserProvider,
) {

    @GetMapping("/format")
    fun getFormatConfig(
        @AuthenticationPrincipal jwt: Jwt,
    ): AnalysisConfigRequest {

        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return configService.getFormatConfig(userId)
    }

    @PutMapping("/format")
    fun updateFormatConfig(
        @Valid @RequestBody request: AnalysisConfigRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): AnalysisConfigRequest {

        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return configService.updateFormatConfig(
            userId,
            request,
        )
    }

    @GetMapping("/lint")
    fun getLintConfig(
        @AuthenticationPrincipal jwt: Jwt,
    ): AnalysisConfigRequest {

        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return configService.getLintConfig(userId)
    }

    @PutMapping("/lint")
    fun updateLintConfig(
        @Valid @RequestBody request: AnalysisConfigRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): AnalysisConfigRequest {

        val userId =
            authenticatedUserProvider.getUserId(jwt)

        return configService.updateLintConfig(
            userId,
            request,
        )
    }
}