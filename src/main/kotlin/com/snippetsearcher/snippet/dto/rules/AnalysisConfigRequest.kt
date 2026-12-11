package com.snippetsearcher.snippet.dto.rules

import jakarta.validation.constraints.Size
import tools.jackson.databind.JsonNode

data class AnalysisConfigRequest(

    @field:Size(max = 50)
    val rules: Map<String, JsonNode> = emptyMap(),
)