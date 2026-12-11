package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class SnippetCreateRequest(

    @field:NotBlank
    @field:Size(max = 255)
    val name: String,

    @field:Size(max = 255)
    val description: String? = null,

    @field:NotBlank
    val code: String,

    @field:NotBlank
    val languageName: String,

    @field:NotBlank
    val version: String,
)