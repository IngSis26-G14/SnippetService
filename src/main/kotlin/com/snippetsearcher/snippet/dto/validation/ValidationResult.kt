package com.snippetsearcher.snippet.dto.validation

sealed class ValidationResult {
    object Success : ValidationResult()

    data class Failed(
        val errors: List<ValidationError>,
    ) : ValidationResult()
}
