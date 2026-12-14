package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class FormatPreviewRequest(
    // Same limits as printscript-service, so invalid requests stop here
    @field:NotBlank
    @field:Size(max = 100_000)
    val content: String,
    @field:NotBlank
    val version: String = "1.1",
)
