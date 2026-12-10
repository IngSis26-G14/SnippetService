package com.snippetsearcher.snippet.exception

import com.snippetsearcher.snippet.dto.validation.ValidationError

class SnippetValidationException(
    message: String,
    val errors: List<ValidationError>,
) : RuntimeException(message)
