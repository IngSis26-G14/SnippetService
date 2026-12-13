package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.NotBlank

data class FormatPreviewRequest(
    val content: String,
    @field:NotBlank
    val version: String = "1.1",
)
