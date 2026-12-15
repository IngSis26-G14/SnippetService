package com.snippetsearcher.snippet.dto

import java.time.LocalDateTime
import java.util.UUID

data class SnippetContentDto(
    val id: UUID,
    val name: String,
    val description: String?,
    val content: String,
    val language: String,
    val extension: String,
    val version: String,
    val author: String,
    val permission: String,
    val compliance: String,
    val createdAt: LocalDateTime,
    val updatedAt: LocalDateTime,
    val lastEngineValidation: EngineValidationSummary? = null,
)

data class EngineValidationSummary(val engineVersion: String, val valid: Boolean)
