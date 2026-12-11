package com.snippetsearcher.snippet.dto.validation

import tools.jackson.databind.JsonNode

data class CodeAnalysisRequest(
    val version: String,
    val content: String,
    val rules: Map<String, JsonNode>,
)