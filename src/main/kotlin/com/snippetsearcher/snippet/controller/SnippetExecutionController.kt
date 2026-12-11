package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.ExecuteSnippetRequest
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.service.SnippetExecutionService
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/snippets/{snippetId}/execute")
class SnippetExecutionController(
    private val executionService: SnippetExecutionService,
) {

    @PostMapping
    fun executeSnippet(
        @PathVariable snippetId: UUID,

        @Valid @RequestBody request: ExecuteSnippetRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): ExecutionResponse {

        return executionService.executeSnippet(
            snippetId = snippetId,
            inputs = request.inputs,
            jwt = jwt,
        )
    }
}