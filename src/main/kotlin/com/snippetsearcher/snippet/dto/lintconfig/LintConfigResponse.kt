package com.snippetsearcher.snippet.dto.lintconfig

import java.util.UUID

data class LintConfigResponse(
    val id: UUID,
    val userId: String,
    val identifierFormat: String?,
    val printlnExpressionAllowed: Boolean?,
    val readInputExpressionAllowed: Boolean?,
)
