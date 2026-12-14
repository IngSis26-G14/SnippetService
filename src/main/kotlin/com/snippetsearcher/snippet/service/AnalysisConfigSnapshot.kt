package com.snippetsearcher.snippet.service

import tools.jackson.databind.JsonNode
import java.util.UUID

enum class AnalysisConfigKind {
    FORMAT,
    LINT,
}

data class AnalysisConfigSnapshot(
    val ownerId: String,
    val kind: AnalysisConfigKind,
    val revision: UUID,
    val rules: Map<String, JsonNode>,
)