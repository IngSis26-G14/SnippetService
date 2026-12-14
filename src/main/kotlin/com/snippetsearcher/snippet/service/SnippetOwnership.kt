package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

fun SnippetPermissionInformation.requireOwnerId(): String {

    return ownerId?.takeIf {
        it.isNotBlank() && it != "unknown"
    } ?: throw ResponseStatusException(
        HttpStatus.BAD_GATEWAY,
        "Missing snippet owner information",
    )
}