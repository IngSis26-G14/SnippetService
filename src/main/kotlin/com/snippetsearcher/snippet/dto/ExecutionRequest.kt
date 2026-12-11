package com.snippetsearcher.snippet.dto.validation

data class ExecutionRequest(
    val version: String,
    val content: String,
    val inputs: List<String>,
)