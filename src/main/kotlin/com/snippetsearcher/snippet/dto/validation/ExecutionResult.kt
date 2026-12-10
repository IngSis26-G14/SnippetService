package com.snippetsearcher.snippet.dto.validation

sealed class ExecutionResult {
    data class Success(
        val output: List<String>,
    ) : ExecutionResult()

    data class Failed(
        val errors: List<ExecutionError>,
    ) : ExecutionResult()
}
