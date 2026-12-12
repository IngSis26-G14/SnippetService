package com.snippetsearcher.snippet.extension

import com.snippetsearcher.snippet.dto.Created
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.SnippetDetailDto
import com.snippetsearcher.snippet.dto.SnippetSummaryDto
import com.snippetsearcher.snippet.dto.SnippetUIDetailDto
import com.snippetsearcher.snippet.dto.SnippetUIFormatDto
import com.snippetsearcher.snippet.models.Language
import com.snippetsearcher.snippet.models.Snippet
import java.time.LocalDateTime
import java.util.UUID

fun SnippetCreateRequest.toSnippet(
    language: Language,
    codeUrl: String,
    sourceRevision: UUID,
    snippetId: UUID,
): Snippet =
    Snippet(
        id = snippetId,
        name = this.name,
        codeUrl = codeUrl,
        sourceRevision = sourceRevision,
        language = language,
        description = this.description,
        version = this.version,
        createdAt = LocalDateTime.now(),
        updatedAt = LocalDateTime.now(),
    )

fun Snippet.toSummaryDto(compliance: String? = null): SnippetSummaryDto =
    SnippetSummaryDto(
        id = this.id,
        name = this.name,
        language = this.language.name,
        version = this.version,
        createdAt = this.createdAt,
        compliance = compliance,
    )

fun Snippet.created(): Created =
    Created(
        id = this.id.toString(),
    )

fun Snippet.toDetailDto(): SnippetDetailDto =
    SnippetDetailDto(
        id = this.id,
        name = this.name,
        description = this.description,
        language = this.language.name,
        version = this.version,
        createdAt = this.createdAt,
        codeUrl = this.codeUrl,
    )

fun Snippet.toUIFormatDto(content: String): SnippetUIFormatDto =
    SnippetUIFormatDto(
        content = content,
    )

fun Snippet.toUIDetailDto(
    content: String,
    username: String,
): SnippetUIDetailDto =
    SnippetUIDetailDto(
        id = this.id,
        name = this.name,
        content = content,
        language = this.language.name,
        extension = "ps",
        compliance = this.createdAt,
        author = username,
    )
