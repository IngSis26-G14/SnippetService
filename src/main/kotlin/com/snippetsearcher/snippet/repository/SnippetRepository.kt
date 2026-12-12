package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Snippet
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Lock
import java.util.UUID

interface SnippetRepository : JpaRepository<Snippet, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM Snippet s WHERE s.id = :id AND s.sourceRevision = :revision")
    fun lockSourceRevision(@Param("id") id: UUID, @Param("revision") revision: UUID): Snippet?

    fun findByNameContainingIgnoreCase(
        name: String,
        pageable: Pageable,
    ): Page<Snippet>

    @Query(
        """
        SELECT s FROM Snippet s
        JOIN FETCH s.language
        WHERE s.id = :id
        """
    )
    fun findByIdWithLanguage(
        @Param("id") id: UUID,
    ): Snippet?

    @Query(
        value = """
            SELECT s FROM Snippet s
            JOIN FETCH s.language
            WHERE s.id IN :snippetIds
            AND (
                CAST(:name AS string) IS NULL
                OR LOWER(s.name) LIKE LOWER(
                    CONCAT('%', CAST(:name AS string), '%')
                )
            )
            AND (
                CAST(:language AS string) IS NULL
                OR LOWER(s.language.name) =
                    LOWER(CAST(:language AS string))
            )
        """,
        countQuery = """
            SELECT COUNT(s) FROM Snippet s
            WHERE s.id IN :snippetIds
            AND (
                CAST(:name AS string) IS NULL
                OR LOWER(s.name) LIKE LOWER(
                    CONCAT('%', CAST(:name AS string), '%')
                )
            )
            AND (
                CAST(:language AS string) IS NULL
                OR LOWER(s.language.name) =
                    LOWER(CAST(:language AS string))
            )
        """
    )
    fun findFilteredSnippets(
        @Param("snippetIds") snippetIds: List<UUID>,
        @Param("name") name: String?,
        @Param("language") language: String?,
        pageable: Pageable,
    ): Page<Snippet>
}