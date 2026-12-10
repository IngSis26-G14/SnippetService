package com.snippetsearcher.snippet.dto.snippets

data class ValidateTokenResponse(
    val userId: String,
    val email: String?,
    val name: String?,
)
