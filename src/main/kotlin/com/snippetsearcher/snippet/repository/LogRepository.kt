package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Log
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

interface LogRepository : JpaRepository<Log, UUID> {

    fun findBySnippetIdAndTagName(
        snippetId: UUID,
        tagName: String,
    ): List<Log>

    fun findByTestId(testId: UUID): List<Log>

    fun findBySnippetIdOrderByDateDesc(
        snippetId: UUID,
    ): List<Log>

    fun findFirstBySnippetIdAndTagNameOrderByDateDesc(
        snippetId: UUID,
        tagName: String,
    ): Log?

    @Query(
        value = """
            SELECT l.*
            FROM log l
            JOIN tag t ON t.id = l.tag_id
            JOIN snippet s ON s.id = l.snippet_id
            JOIN lint_config c
                ON c.user_id = l.config_owner_id
                AND c.revision = l.config_revision
            WHERE s.id = :snippetId
                AND t.name = 'lint'
                AND c.user_id = :ownerId
                AND l.source_revision = s.source_revision
                AND s.source_revision = COALESCE(
                    CAST(:sourceRevision AS UUID),
                    s.source_revision
                )
            ORDER BY l.date DESC, l.id DESC
            LIMIT 1
        """,
        nativeQuery = true,
    )
    fun findCurrentLintLog(
        @Param("snippetId") snippetId: UUID,
        @Param("ownerId") ownerId: String,
        @Param("sourceRevision") sourceRevision: UUID?,
    ): Log?

    @Query(
        value = """
            SELECT l.*
            FROM log l
            JOIN tag t ON t.id = l.tag_id
            JOIN snippet s ON s.id = l.snippet_id
            JOIN format_config c
                ON c.user_id = l.config_owner_id
                AND c.revision = l.config_revision
            WHERE s.id = :snippetId
                AND t.name = 'format'
                AND c.user_id = :ownerId
                AND l.source_revision = s.source_revision
                AND s.source_revision = COALESCE(
                    CAST(:sourceRevision AS UUID),
                    s.source_revision
                )
            ORDER BY l.date DESC, l.id DESC
            LIMIT 1
        """,
        nativeQuery = true,
    )
    fun findCurrentFormatLog(
        @Param("snippetId") snippetId: UUID,
        @Param("ownerId") ownerId: String,
        @Param("sourceRevision") sourceRevision: UUID?,
    ): Log?
}