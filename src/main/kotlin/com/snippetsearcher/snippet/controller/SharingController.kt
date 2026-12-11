package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.ShareSnippetRequest
import com.snippetsearcher.snippet.dto.SharedUserDto
import com.snippetsearcher.snippet.service.SharingService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/snippets/{snippetId}")
class SharingController(
    private val sharingService: SharingService,
) {

    @PostMapping("/share")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun shareSnippet(
        @PathVariable snippetId: UUID,

        @Valid @RequestBody request: ShareSnippetRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ) {

        sharingService.shareSnippet(
            snippetId = snippetId,
            targetUserEmail = request.targetUserEmail,
            jwt = jwt,
        )
    }

    @GetMapping("/users")
    fun getSharedUsers(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): List<SharedUserDto> {

        return sharingService.getSharedUsers(
            snippetId,
            jwt,
        )
    }

    @DeleteMapping("/users/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revokePermission(
        @PathVariable snippetId: UUID,

        @PathVariable userId: String,

        @AuthenticationPrincipal jwt: Jwt,
    ) {

        sharingService.revokePermission(
            snippetId = snippetId,
            targetUserId = userId,
            jwt = jwt,
        )
    }
}