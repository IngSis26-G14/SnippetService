package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.Created
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.service.SnippetService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/snippets")
class SnippetController(
    private val snippetService: SnippetService,
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun createSnippet(
        @Valid @RequestBody request: SnippetCreateRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): Created {

        return snippetService.createSnippet(
            request,
            jwt,
        )
    }
}