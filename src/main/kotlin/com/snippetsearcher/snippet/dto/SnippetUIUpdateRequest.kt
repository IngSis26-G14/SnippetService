package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.Size

/**
 * Partial update: only the fields present change. At least one is required.
 * - content: new source code (validated with the snippet's PrintScript version)
 * - name: cannot be blank
 * - description: an empty string clears it
 */
data class SnippetUIUpdateRequest(
    @field:Size(max = 100_000)
    val content: String? = null,

    @field:Size(max = 255)
    val name: String? = null,

    @field:Size(max = 255)
    val description: String? = null,
)
