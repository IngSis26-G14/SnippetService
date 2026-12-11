package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.Size

data class ExecuteSnippetRequest(

    @field:Size(max = 1000)
    val inputs: List<String> = emptyList(),
)