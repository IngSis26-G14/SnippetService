package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.Size

/** Partial update. Omitted/null fields keep their value; an empty description clears it. */
data class SnippetUIUpdateRequest(
    @field:Size(max = 100_000)
    val content: String? = null,

    @field:Size(max = 255)
    val name: String? = null,

    @field:Size(max = 255)
    val description: String? = null,

    @field:Size(max = 255)
    val languageName: String? = null,

    @field:Size(max = 255)
    val version: String? = null,
)
