package com.snippetsearcher.snippet.service

import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime
import java.util.UUID

@Service
class SnippetPersistenceService(
    private val jdbcTemplate: JdbcTemplate,
) {

    @Transactional
    fun replaceSource(
        snippetId: UUID,
        expectedRevision: UUID,
        newRevision: UUID,
        codeUrl: String,
    ) {

        val updatedRows = jdbcTemplate.update(
            """
            UPDATE snippet
            SET updated_at = ?, source_revision = ?, code_url = ?
            WHERE id = ? AND source_revision = ?
            """.trimIndent(),
            LocalDateTime.now(),
            newRevision,
            codeUrl,
            snippetId,
            expectedRevision,
        )

        if (updatedRows != 1) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Snippet source changed or was deleted"
            )
        }

        // Remove outdated linting and formatting results
        jdbcTemplate.update(
            """
            DELETE FROM log
            WHERE snippet_id = ?
            AND tag_id IN (
                SELECT id FROM tag
                WHERE name IN ('lint', 'format')
            )
            """.trimIndent(),
            snippetId,
        )
    }

    /** Changes name and/or description; [update] fields that are null/unchanged keep their value. */
    @Transactional
    fun updateMetadata(snippetId: UUID, update: SnippetMetadataUpdate) {
        val updatedRows = jdbcTemplate.update(
            """
            UPDATE snippet
            SET name = COALESCE(?, name),
                description = CASE WHEN ? THEN ? ELSE description END,
                updated_at = ?
            WHERE id = ?
            """.trimIndent(),
            update.name,
            update.descriptionChanged,
            update.description,
            LocalDateTime.now(),
            snippetId,
        )
        if (updatedRows != 1) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Snippet not found")
        }
    }

    @Transactional
    fun deleteSnippetMetadata(snippetId: UUID, expectedRevision: UUID) {
        val revisions = jdbcTemplate.queryForList(
            "SELECT source_revision FROM snippet WHERE id = ? FOR UPDATE",
            UUID::class.java, snippetId,
        )
        if (revisions.singleOrNull() != expectedRevision) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Snippet source changed or was deleted")
        }

        // 1. Delete logs associated with the snippet
        // or any of its tests.
        jdbcTemplate.update(
            """
            DELETE FROM log
            WHERE snippet_id = ?
            OR test_id IN (
                SELECT id FROM test
                WHERE snippet_id = ?
            )
            """.trimIndent(),
            snippetId,
            snippetId,
        )

        // 2. Delete the snippet's test cases.
        jdbcTemplate.update(
            """
            DELETE FROM test
            WHERE snippet_id = ?
            """.trimIndent(),
            snippetId,
        )

        // 3. Delete the snippet itself.
        val deletedRows = jdbcTemplate.update(
            """
            DELETE FROM snippet
            WHERE id = ?
            """.trimIndent(),
            snippetId,
        )

        if (deletedRows != 1) {
            throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )
        }
    }
}