package com.snippetsearcher.snippet.dto.validation

data class ValidationRequest(
    val version: String,
    val content: String,
)