package com.snippetsearcher.snippet.dto.tests

data class ExecutionDto(
    val output: List<String>,
    val errors: List<ExecutionErrorDto>,
)
