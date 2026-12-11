package com.snippetsearcher.snippet.dto.validation

data class FormatResponse(
    val success: Boolean,
    val formattedCode: String?,
    val errors: List<ValidationError>,
)