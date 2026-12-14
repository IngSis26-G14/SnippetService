package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.LintConfig
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
interface LintConfigRepository :
    JpaRepository<LintConfig, UUID> {

    fun findByUserId(userId: String): LintConfig?

    @Modifying
    @Query(
        value = """
            INSERT INTO lint_config (
                id,
                user_id,
                config,
                revision
            )
            VALUES (:id, :userId, '{}', :id)
            ON CONFLICT (user_id) DO NOTHING
        """,
        nativeQuery = true,
    )
    fun insertDefaultIfAbsent(
        @Param("id") id: UUID,
        @Param("userId") userId: String,
    ): Int

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT c
        FROM LintConfig c
        WHERE c.userId = :userId
    """)
    fun findLockedByUserId(
        @Param("userId") userId: String,
    ): LintConfig?
}