package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.annotation.Propagation
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

data class OwnershipRecord(val id: UUID, val owner: String?, val state: String, val attempts: Int)

@Service
class OwnershipLifecycle(
    private val jdbc: JdbcTemplate,
    private val snippets: SnippetRepository,
    private val configs: AnalysisConfigService,
    private val producer: AnalysisEventProducer,
) {
    fun get(id: UUID): OwnershipRecord? = jdbc.query(
        "SELECT snippet_id,owner_id,state,attempts FROM snippet_ownership_lifecycle WHERE snippet_id=?",
        { row, _ -> OwnershipRecord(row.getObject(1, UUID::class.java), row.getString(2), row.getString(3), row.getInt(4)) },
        id,
    ).firstOrNull()

    fun requireActive(id: UUID): String {
        val record = get(id)
        if (record?.state != "ACTIVE") throw ResponseStatusException(HttpStatus.NOT_FOUND, "Snippet unavailable")
        return record.owner!!
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun lockActive(id: UUID): String {
        val record = jdbc.query(
            "SELECT owner_id,state FROM snippet_ownership_lifecycle WHERE snippet_id=? FOR UPDATE",
            { row, _ -> row.getString(1) to row.getString(2) }, id,
        ).firstOrNull()
        if (record?.second != "ACTIVE") throw ResponseStatusException(HttpStatus.NOT_FOUND, "Snippet unavailable")
        return record.first
    }

    @Transactional
    fun create(snippet: Snippet, owner: String) {
        snippets.saveAndFlush(snippet)
        jdbc.update(
            "INSERT INTO snippet_ownership_lifecycle(snippet_id,owner_id,state) VALUES (?,?,'PENDING_REGISTRATION')",
            snippet.id, owner,
        )
    }

    @Transactional
    fun activate(id: UUID, owner: String): Boolean {

        val revisions = configs.lockProducerRevisions(owner)

        val changed = jdbc.update("""
            UPDATE snippet_ownership_lifecycle
            SET state='ACTIVE',attempts=0,
                next_attempt_at=now(),updated_at=now(),
                last_error=NULL
            WHERE snippet_id=?
              AND owner_id=?
              AND state='PENDING_REGISTRATION'
        """.trimIndent(), id, owner) == 1

        if (changed && revisions != null) {

            producer.enqueueActivation(
                id,
                owner,
                revisions,
            )
        }

        return changed
    }

    @Transactional
    fun resolve(id: UUID, owner: String): Boolean {

        val revisions = configs.lockProducerRevisions(owner)

        val changed = jdbc.update("""
            UPDATE snippet_ownership_lifecycle
            SET state='ACTIVE',owner_id=?,attempts=0,
                next_attempt_at=now(),updated_at=now(),
                last_error=NULL
            WHERE snippet_id=?
              AND owner_id IS NULL
              AND state='UNRESOLVED'
        """.trimIndent(), owner, id) == 1

        if (changed && revisions != null) {

            producer.enqueueActivation(
                id,
                owner,
                revisions,
            )
        }

        return changed
    }

    @Transactional
    fun deleted(id: UUID, owner: String): Boolean =
        jdbc.update("""
            UPDATE snippet_ownership_lifecycle SET state='DELETED',attempts=0,next_attempt_at=now(),updated_at=now(),last_error=NULL
            WHERE snippet_id=? AND owner_id=? AND state='PENDING_DELETION'
        """.trimIndent(), id, owner) == 1

    @Transactional
    fun fail(record: OwnershipRecord, exception: Exception) {
        val conflict = exception is ResponseStatusException &&
            exception.statusCode.value() in setOf(403, 409)
        val delay = if (conflict) 86_400L else
            (1L shl record.attempts.coerceAtMost(10)).coerceAtMost(3600)
        val diagnostic = if (conflict) "OWNERSHIP_CONFLICT_${exception.statusCode.value()}"
            else exception.javaClass.simpleName
        jdbc.update("""
            UPDATE snippet_ownership_lifecycle SET attempts=attempts+1,
                next_attempt_at=now() + (? * interval '1 second'),
                updated_at=now(),last_error=?
            WHERE snippet_id=? AND owner_id IS NOT DISTINCT FROM ?
              AND state IN ('UNRESOLVED','PENDING_REGISTRATION','PENDING_DELETION')
              AND state=? AND attempts=?
        """.trimIndent(), delay,
            diagnostic.take(255), record.id, record.owner, record.state, record.attempts)
    }

    fun eligible(limit: Int): List<OwnershipRecord> = jdbc.query("""
        SELECT snippet_id,owner_id,state,attempts FROM snippet_ownership_lifecycle
        WHERE state IN ('UNRESOLVED','PENDING_REGISTRATION','PENDING_DELETION')
          AND next_attempt_at <= now()
        ORDER BY next_attempt_at,snippet_id LIMIT ?
    """.trimIndent(), { row, _ ->
        OwnershipRecord(row.getObject(1, UUID::class.java), row.getString(2), row.getString(3), row.getInt(4))
    }, limit)
}
