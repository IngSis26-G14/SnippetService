package com.snippetsearcher.snippet.dto.validation

data class ExecutionResponse(
    val success: Boolean,
    val output: List<String>,
    val errors: List<ValidationError>,
)