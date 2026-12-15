package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.EngineValidationSummary
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class EngineValidationCandidate(
    val snippetId: UUID,
    val sourceRevision: UUID,
    val assetKey: String,
    val languageVersion: String,
    val engineVersion: String,
)

@Service
class EngineRevalidationPersistence(
    private val jdbc: JdbcTemplate,
    private val snippets: SnippetRepository,
    private val lifecycle: OwnershipLifecycle,
    private val logs: LogService,
) {
    // Historical evidence for this exact source, not a claim about a pending or undiscovered release.
    fun lastCompleted(snippetId: UUID, sourceRevision: UUID): EngineValidationSummary? = jdbc.query(
        """
        SELECT engine_version, state FROM engine_revalidation
        WHERE snippet_id = ? AND source_revision = ? AND completed_at IS NOT NULL
        ORDER BY completed_at DESC, engine_version DESC
        LIMIT 1
        """.trimIndent(),
        { row, _ -> EngineValidationSummary(row.getString(1), row.getString(2) == "VALID") },
        snippetId, sourceRevision,
    ).firstOrNull()

    // Absence of a ledger row means work is due. A pending row holds durable retry metadata.
    fun eligible(engine: String, limit: Int): List<EngineValidationCandidate> = jdbc.query(
        """
        SELECT s.id, s.source_revision, s.code_url, s.version
        FROM snippet s
        JOIN snippet_ownership_lifecycle o ON o.snippet_id = s.id AND o.state = 'ACTIVE'
        LEFT JOIN engine_revalidation r ON r.snippet_id = s.id
          AND r.source_revision = s.source_revision AND r.engine_version = ?
        WHERE r.snippet_id IS NULL OR (r.state = 'PENDING' AND r.next_attempt_at <= now())
        ORDER BY r.next_attempt_at NULLS FIRST, s.id
        LIMIT ?
        """.trimIndent(),
        { row, _ -> EngineValidationCandidate(
            row.getObject(1, UUID::class.java), row.getObject(2, UUID::class.java),
            row.getString(3).substringAfterLast('/'), row.getString(4), engine,
        ) }, engine, limit,
    )

    @Transactional
    fun complete(candidate: EngineValidationCandidate, response: ValidationResponse): Boolean {
        // Same lifecycle -> source lock order as the existing persistence paths.
        lifecycle.lockActive(candidate.snippetId)
        val snippet = snippets.lockSourceRevision(candidate.snippetId, candidate.sourceRevision)
            ?: return false
        val state = state(candidate)
        if (state == "VALID" || state == "INVALID") return false
        val log = logs.logEngineValidation(snippet, response.errors, candidate.engineVersion)
        jdbc.update(
            """
            INSERT INTO engine_revalidation
                (snippet_id, source_revision, engine_version, state, attempts, completed_at, log_id)
            VALUES (?, ?, ?, ?, 1, now(), ?)
            ON CONFLICT (snippet_id, source_revision, engine_version) DO UPDATE
            SET state = EXCLUDED.state, attempts = engine_revalidation.attempts + 1,
                completed_at = now(), log_id = EXCLUDED.log_id, last_error = NULL
            """.trimIndent(), candidate.snippetId, candidate.sourceRevision, candidate.engineVersion,
            if (response.valid) "VALID" else "INVALID", log.id,
        )
        return true
    }

    @Transactional
    fun retry(candidate: EngineValidationCandidate, failure: Exception) {
        lifecycle.lockActive(candidate.snippetId)
        if (snippets.lockSourceRevision(candidate.snippetId, candidate.sourceRevision) == null) return
        jdbc.update(
            """
            INSERT INTO engine_revalidation
                (snippet_id, source_revision, engine_version, state, attempts, next_attempt_at, last_error)
            VALUES (?, ?, ?, 'PENDING', 1, now() + interval '10 seconds', ?)
            ON CONFLICT (snippet_id, source_revision, engine_version) DO UPDATE
            SET attempts = engine_revalidation.attempts + 1,
                next_attempt_at = now() + (LEAST(300, 10 * (engine_revalidation.attempts + 1)) * interval '1 second'),
                last_error = EXCLUDED.last_error
            WHERE engine_revalidation.state = 'PENDING'
            """.trimIndent(), candidate.snippetId, candidate.sourceRevision, candidate.engineVersion,
            failure.javaClass.simpleName.take(255),
        )
    }

    private fun state(candidate: EngineValidationCandidate): String? = jdbc.query(
        "SELECT state FROM engine_revalidation WHERE snippet_id = ? AND source_revision = ? AND engine_version = ?",
        { row, _ -> row.getString(1) }, candidate.snippetId, candidate.sourceRevision, candidate.engineVersion,
    ).firstOrNull()
}
