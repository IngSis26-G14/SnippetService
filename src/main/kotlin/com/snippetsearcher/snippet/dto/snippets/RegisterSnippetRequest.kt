package com.snippetsearcher.snippet.dto.snippets

import java.util.UUID

data class RegisterSnippetRequest(
    val snippetId: UUID,
    val ownerId: String,
)
