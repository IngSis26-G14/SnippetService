package com.snippetsearcher.snippet.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

data class TestCreateRequest(

    @field:NotBlank
    @field:Size(max = 255)
    val name: String,

    @field:Size(max = 1000)
    val input: List<@Size(max = 255) String> = emptyList(),

    @field:Size(max = 1000)
    val output: List<@Size(max = 255) String> = emptyList(),
)