package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.Created
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.service.SnippetService
import com.snippetsearcher.snippet.service.PendingCreation
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import com.snippetsearcher.snippet.dto.SnippetContentDto
import com.snippetsearcher.snippet.dto.paginatedsnippets.PaginatedSnippetsResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.DeleteMapping

@RestController
@RequestMapping("/snippets")
class SnippetController(
    private val snippetService: SnippetService,
) {

    @ExceptionHandler(PendingCreation::class)
    fun pending(exception: PendingCreation): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(HttpStatus.ACCEPTED).body(
            mapOf("id" to exception.snippetId.toString(), "status" to "PENDING_REGISTRATION")
        )

    @GetMapping("/{snippetId}/status")
    fun status(@PathVariable snippetId: UUID, @AuthenticationPrincipal jwt: Jwt): Map<String, String> =
        mapOf("id" to snippetId.toString(), "status" to snippetService.lifecycleStatus(snippetId, jwt))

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

    @GetMapping("/{snippetId}")
    fun getSnippet(
        @PathVariable snippetId: UUID,
        @AuthenticationPrincipal jwt: Jwt,
    ): SnippetContentDto {

        return snippetService.getSnippet(
            snippetId,
            jwt,
        )
    }

    @GetMapping
    fun listSnippets(

        @AuthenticationPrincipal jwt: Jwt,

        @RequestParam(defaultValue = "0")
        page: Int,

        @RequestParam(defaultValue = "10")
        pageSize: Int,

        @RequestParam(required = false)
        name: String?,

        @RequestParam(required = false)
        language: String?,

        @RequestParam(defaultValue = "all")
        scope: String,

        @RequestParam(defaultValue = "all")
        compliance: String,

        @RequestParam(defaultValue = "createdAt")
        sortBy: String,

        @RequestParam(defaultValue = "desc")
        direction: String,

        ): PaginatedSnippetsResponse {

        return snippetService.listSnippets(
            jwt = jwt,
            page = page,
            pageSize = pageSize,
            name = name,
            language = language,
            scope = scope,
            compliance = compliance,
            sortBy = sortBy,
            direction = direction,
        )
    }

    @PutMapping("/{snippetId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun updateSnippet(
        @PathVariable snippetId: UUID,

        @Valid @RequestBody request: SnippetUIUpdateRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ) {
        snippetService.updateSnippet(
            snippetId,
            request,
            jwt,
        )
    }

    @DeleteMapping("/{snippetId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteSnippet(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ) {
        snippetService.deleteSnippet(
            snippetId,
            jwt,
        )
    }
}