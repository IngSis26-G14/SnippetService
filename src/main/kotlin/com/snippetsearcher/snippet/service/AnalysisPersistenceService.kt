package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.validation.ValidationError
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Service
class AnalysisPersistenceService(
    private val snippetRepository: SnippetRepository,
    private val lifecycle: OwnershipLifecycle,
    private val logService: LogService,
    private val configService: AnalysisConfigService,
) {

    @Transactional
    fun saveFormatting(
        snippetId: UUID,
        expectedRevision: UUID,
        formattedCode: String,
        rulesApplied: String,
        configSnapshot: AnalysisConfigSnapshot,
    ) {

        require(
            configSnapshot.kind == AnalysisConfigKind.FORMAT
        ) {
            "Expected a formatting configuration"
        }

        // 1. Lock and verify configuration revision
        configService.requireCurrent(configSnapshot)

        // 2. Lock and verify source revision
        if (lifecycle.lockActive(snippetId) != configSnapshot.ownerId) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Snippet owner changed during formatting")
        }
        val snippet = snippetRepository.lockSourceRevision(
            snippetId,
            expectedRevision,
        ) ?: throw ResponseStatusException(
            HttpStatus.CONFLICT,
            "Snippet changed during formatting",
        )

        // 3. Persist the verified result
        logService.logFormatting(
            snippet = snippet,
            formattedCode = formattedCode,
            rulesApplied = rulesApplied,
            configSnapshot = configSnapshot,
        )
    }

    @Transactional
    fun saveLinting(
        snippetId: UUID,
        expectedRevision: UUID,
        violations: List<ValidationError>,
        configSnapshot: AnalysisConfigSnapshot,
    ) {

        require(
            configSnapshot.kind == AnalysisConfigKind.LINT
        ) {
            "Expected a linting configuration"
        }

        // 1. Lock and verify configuration revision
        configService.requireCurrent(configSnapshot)

        // 2. Lock and verify source revision
        if (lifecycle.lockActive(snippetId) != configSnapshot.ownerId) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Snippet owner changed during linting")
        }
        val snippet = snippetRepository.lockSourceRevision(
            snippetId,
            expectedRevision,
        ) ?: throw ResponseStatusException(
            HttpStatus.CONFLICT,
            "Snippet changed during linting",
        )

        // 3. Persist the verified result
        logService.logLinting(
            snippet = snippet,
            violations = violations,
            configSnapshot = configSnapshot,
        )
    }
}
