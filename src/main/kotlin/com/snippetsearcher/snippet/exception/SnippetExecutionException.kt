package com.snippetsearcher.snippet.exception

import com.snippetsearcher.snippet.dto.validation.ExecutionError

class SnippetExecutionException(
    message: String,
    val errors: List<ExecutionError>,
) : RuntimeException(message)
