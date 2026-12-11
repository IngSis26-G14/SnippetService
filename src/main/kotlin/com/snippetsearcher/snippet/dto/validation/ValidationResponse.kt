package com.snippetsearcher.snippet.dto.validation

data class ValidationResponse(
    val valid: Boolean,
    val errors: List<ValidationError>,
)