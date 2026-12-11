package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.validation.ValidationError
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.util.UUID

@Service
class AnalysisPersistenceService(
    private val snippetRepository: SnippetRepository,
    private val logService: LogService,
) {

    @Transactional
    fun saveFormatting(
        snippetId: UUID,
        expectedUpdatedAt: LocalDateTime,
        formattedCode: String,
        rulesApplied: String,
    ) {

        val snippet = snippetRepository
            .findById(snippetId)
            .orElseThrow {
                ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Snippet not found"
                )
            }

        if (snippet.updatedAt != expectedUpdatedAt) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Snippet changed during formatting"
            )
        }

        logService.logFormatting(
            snippet = snippet,
            formattedCode = formattedCode,
            rulesApplied = rulesApplied,
        )
    }

    @Transactional
    fun saveLinting(
        snippetId: UUID,
        expectedUpdatedAt: LocalDateTime,
        violations: List<ValidationError>,
    ) {

        val snippet = snippetRepository
            .findById(snippetId)
            .orElseThrow {
                ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Snippet not found"
                )
            }

        if (snippet.updatedAt != expectedUpdatedAt) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Snippet changed during linting"
            )
        }

        logService.logLinting(
            snippet = snippet,
            violations = violations,
        )
    }
}