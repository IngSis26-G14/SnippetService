package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

data class ClaimedAnalysisEvent(val event: AnalysisEvent, val claimToken: UUID, val attempts: Int)

@Repository
class AnalysisOutboxRepository(private val jdbc: JdbcTemplate) {
    /** Joins the caller's business transaction. No network operation occurs here. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(event: AnalysisEvent) {
        require(event.userId.isNotBlank()) { "An event identity is required" }
        require(event.sourceRevision != null) { "A source revision is required" }
        when (event.type) {
            AnalysisEventType.FORMAT, AnalysisEventType.LINT ->
                require(event.configRevision != null) { "A configuration revision is required" }
            AnalysisEventType.TEST_EXECUTION ->
                require(event.configRevision == null) { "Test execution has no configuration revision" }
        }
        jdbc.update("""
            INSERT INTO analysis_outbox(event_id,event_type,snippet_id,user_id,source_revision,
                                        config_revision,created_at)
            VALUES (?,?,?,?,?,?,?)
        """.trimIndent(), event.eventId, event.type.name, event.snippetId, event.userId,
            event.sourceRevision, event.configRevision, OffsetDateTime.ofInstant(event.createdAt, java.time.ZoneOffset.UTC))
    }

    /** Claims are committed before Redis is contacted. Expired claims are eligible again. */
    @Transactional
    fun claim(batchSize: Int, leaseMillis: Long): List<ClaimedAnalysisEvent> {
        require(batchSize in 1..100 && leaseMillis in 1..3_600_000)
        val token = UUID.randomUUID()
        return jdbc.query("""
            WITH picked AS (
                SELECT event_id FROM analysis_outbox
                WHERE (state='PENDING' AND next_attempt_at <= now())
                   OR (state='CLAIMED' AND claim_expires_at <= now())
                ORDER BY created_at,event_id
                LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE analysis_outbox o SET state='CLAIMED',claim_token=?,
                claim_expires_at=now() + (? * interval '1 millisecond'),attempts=o.attempts+1
            FROM picked WHERE o.event_id=picked.event_id
            RETURNING o.event_id,o.event_type,o.snippet_id,o.user_id,o.source_revision,
                      o.config_revision,o.created_at,o.claim_token,o.attempts
        """.trimIndent(), { row: ResultSet, _: Int ->
            ClaimedAnalysisEvent(
                AnalysisEvent(
                    eventId = row.getObject("event_id", UUID::class.java),
                    type = AnalysisEventType.valueOf(row.getString("event_type")),
                    snippetId = row.getObject("snippet_id", UUID::class.java),
                    userId = row.getString("user_id"),
                    createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    sourceRevision = row.getObject("source_revision", UUID::class.java),
                    configRevision = row.getObject("config_revision", UUID::class.java),
                ), row.getObject("claim_token", UUID::class.java), row.getInt("attempts"),
            )
        }, batchSize, token, leaseMillis)
    }

    @Transactional
    fun markPublished(claim: ClaimedAnalysisEvent): Boolean = jdbc.update("""
        UPDATE analysis_outbox SET state='PUBLISHED',published_at=now(),claim_token=NULL,
            claim_expires_at=NULL,last_error=NULL
        WHERE event_id=? AND state='CLAIMED' AND claim_token=? AND claim_expires_at>now()
    """.trimIndent(), claim.event.eventId, claim.claimToken) == 1

    @Transactional
    fun fail(claim: ClaimedAnalysisEvent, failure: Exception): Boolean {
        val exponent = (claim.attempts - 1).coerceIn(0, 12)
        val delaySeconds = (1L shl exponent).coerceAtMost(3600)
        return jdbc.update("""
            UPDATE analysis_outbox SET state='PENDING',claim_token=NULL,claim_expires_at=NULL,
                next_attempt_at=now() + (? * interval '1 second'),last_error=?
            WHERE event_id=? AND state='CLAIMED' AND claim_token=? AND claim_expires_at>now()
        """.trimIndent(), delaySeconds, failure.javaClass.simpleName.take(255),
            claim.event.eventId, claim.claimToken) == 1
    }
}
