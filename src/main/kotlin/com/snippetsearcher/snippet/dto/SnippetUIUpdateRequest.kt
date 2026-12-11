package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.NotBlank

data class SnippetUIUpdateRequest(
    @field:NotBlank
    val content: String,
)