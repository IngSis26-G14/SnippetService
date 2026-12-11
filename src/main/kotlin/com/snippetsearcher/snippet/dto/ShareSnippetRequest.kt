package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class ShareSnippetRequest(

    @field:NotBlank
    @field:Email
    @field:Size(max = 255)
    val targetUserEmail: String,
)