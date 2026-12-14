package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

data class ProcessingClaim(
    val eventId: UUID,
    val claimToken: UUID,
    val attempts: Int,
)

data class EffectiveRevisions(
    val ownerId: String,
    val sourceRevision: UUID,
    val configRevision: UUID?,
)

enum class TerminalProcessingState {
    COMPLETED,
    SKIPPED,
}

sealed interface ClaimResult {

    data class Acquired(
        val claim: ProcessingClaim,
    ) : ClaimResult

    data object Terminal : ClaimResult

    data object Busy : ClaimResult

    data object InvalidPayload : ClaimResult

    data object Exhausted : ClaimResult
}

class LostProcessingClaim(
    eventId: UUID,
) : RuntimeException(
    "Processing claim is no longer valid for event $eventId"
)

@Repository
class AnalysisProcessingRepository(
    private val jdbc: JdbcTemplate,
) {

    private data class StoredProcessing(
        val state: String,
        val payloadHash: String,
    )

    // Initialize or acquire a processing claim.

    @Transactional
    fun claim(
        event: AnalysisEvent,
        leaseMillis: Long,
        maxAttempts: Int = 5,
    ): ClaimResult {

        require(maxAttempts in 1..100)

        require(leaseMillis in 10_000..3_600_000)

        if (!validPayload(event)) {
            return ClaimResult.InvalidPayload
        }

        val payloadHash = fingerprint(event)

        jdbc.update(
            """
            INSERT INTO analysis_event_processing (
                event_id,
                event_type,
                snippet_id,
                payload_hash
            )
            VALUES (?, ?, ?, ?)
            ON CONFLICT (event_id) DO NOTHING
            """.trimIndent(),
            event.eventId,
            event.type.name,
            event.snippetId,
            payloadHash,
        )

        val existing = jdbc.query(
            """
            SELECT state, payload_hash
            FROM analysis_event_processing
            WHERE event_id = ?
            FOR UPDATE
            """.trimIndent(),
            { row, _ ->
                StoredProcessing(
                    state = row.getString("state"),
                    payloadHash = row.getString("payload_hash"),
                )
            },
            event.eventId,
        ).single()

        if (existing.payloadHash != payloadHash) {
            return ClaimResult.InvalidPayload
        }

        if (existing.state in setOf("COMPLETED", "SKIPPED")) {
            return ClaimResult.Terminal
        }

        if (existing.state == "FAILED") {
            return ClaimResult.Exhausted
        }

        val exhausted = jdbc.update(
            """
            UPDATE analysis_event_processing
            SET state = 'FAILED',
                claim_token = NULL,
                claim_expires_at = NULL,
                completed_at = clock_timestamp(),
                updated_at = clock_timestamp(),
                last_error = COALESCE(
                    last_error,
                    'ATTEMPTS_EXHAUSTED'
                )
            WHERE event_id = ?
              AND attempts >= ?
              AND (
                  state = 'PENDING'
                  OR (
                      state = 'PROCESSING'
                      AND claim_expires_at <= clock_timestamp()
                  )
              )
            """.trimIndent(),
            event.eventId,
            maxAttempts,
        )

        if (exhausted == 1) {
            return ClaimResult.Exhausted
        }

        val token = UUID.randomUUID()

        val attempts = jdbc.query(
            """
            UPDATE analysis_event_processing
            SET state = 'PROCESSING',
                claim_token = ?,
                claim_expires_at = clock_timestamp()
                    + (? * interval '1 millisecond'),
                attempts = attempts + 1,
                updated_at = clock_timestamp()
            WHERE event_id = ?
              AND attempts < ?
              AND (
                  state = 'PENDING'
                  OR (
                      state = 'PROCESSING'
                      AND claim_expires_at <= clock_timestamp()
                  )
              )
            RETURNING attempts
            """.trimIndent(),
            { row, _ -> row.getInt("attempts") },
            token,
            leaseMillis,
            event.eventId,
            maxAttempts,
        ).singleOrNull()

        return if (attempts == null) {

            ClaimResult.Busy

        } else {

            ClaimResult.Acquired(
                ProcessingClaim(
                    eventId = event.eventId,
                    claimToken = token,
                    attempts = attempts,
                )
            )
        }
    }

    // Verify the current claim while holding its database lock.

    @Transactional(propagation = Propagation.MANDATORY)
    fun requireValidClaim(
        claim: ProcessingClaim,
    ) {

        if (!hasValidLockedClaim(claim)) {
            throw LostProcessingClaim(claim.eventId)
        }
    }

    // Extend the lease of an existing valid claim.

    @Transactional
    fun renew(
        claim: ProcessingClaim,
        leaseMillis: Long,
    ): Boolean {

        require(leaseMillis in 10_000..3_600_000)

        if (!hasValidLockedClaim(claim)) {
            return false
        }

        return jdbc.update(
            """
            UPDATE analysis_event_processing
            SET claim_expires_at = clock_timestamp()
                    + (? * interval '1 millisecond'),
                updated_at = clock_timestamp()
            WHERE event_id = ?
              AND state = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """.trimIndent(),
            leaseMillis,
            claim.eventId,
            claim.claimToken,
        ) == 1
    }

    // Release a failed processing attempt for future retries.

    @Transactional
    fun release(
        claim: ProcessingClaim,
        failure: Exception,
    ): Boolean {

        if (!hasValidLockedClaim(claim)) {
            return false
        }

        return jdbc.update(
            """
            UPDATE analysis_event_processing
            SET state = 'PENDING',
                claim_token = NULL,
                claim_expires_at = NULL,
                last_error = ?,
                updated_at = clock_timestamp()
            WHERE event_id = ?
              AND state = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """.trimIndent(),
            failure.javaClass.simpleName.take(255),
            claim.eventId,
            claim.claimToken,
        ) == 1
    }

    // Persist revision identities once and preserve them across retries.

    @Transactional
    fun pinRevisions(
        claim: ProcessingClaim,
        revisions: EffectiveRevisions,
    ): EffectiveRevisions {

        require(revisions.ownerId.isNotBlank())

        requireValidClaim(claim)

        val existing = getPinnedRevisions(claim.eventId)

        if (existing != null) {
            return existing
        }

        val changed = jdbc.update(
            """
            UPDATE analysis_event_processing
            SET effective_owner_id = ?,
                effective_source_revision = ?,
                effective_config_revision = ?,
                updated_at = clock_timestamp()
            WHERE event_id = ?
              AND state = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
              AND effective_owner_id IS NULL
            """.trimIndent(),
            revisions.ownerId,
            revisions.sourceRevision,
            revisions.configRevision,
            claim.eventId,
            claim.claimToken,
        )

        if (changed != 1) {
            throw LostProcessingClaim(claim.eventId)
        }

        return revisions
    }

    // Record a terminal processing outcome.
    // Must join the transaction that persists analysis results.

    @Transactional(propagation = Propagation.MANDATORY)
    fun complete(
        claim: ProcessingClaim,
        state: TerminalProcessingState,
        reason: String? = null,
    ) {

        require(
            reason == null ||
                    reason.matches(Regex("[A-Z0-9_]{1,100}"))
        )

        requireValidClaim(claim)

        if (state == TerminalProcessingState.COMPLETED) {

            check(getPinnedRevisions(claim.eventId) != null) {
                "Cannot complete an event without pinned revisions"
            }
        }

        val changed = jdbc.update(
            """
            UPDATE analysis_event_processing
            SET state = ?,
                claim_token = NULL,
                claim_expires_at = NULL,
                completed_at = clock_timestamp(),
                updated_at = clock_timestamp(),
                last_error = ?
            WHERE event_id = ?
              AND state = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """.trimIndent(),
            state.name,
            reason,
            claim.eventId,
            claim.claimToken,
        )

        if (changed != 1) {
            throw LostProcessingClaim(claim.eventId)
        }
    }

    // Internal claim verification.

    private fun hasValidLockedClaim(
        claim: ProcessingClaim,
    ): Boolean {

        val exists = jdbc.queryForList(
            """
            SELECT event_id
            FROM analysis_event_processing
            WHERE event_id = ?
            FOR UPDATE
            """.trimIndent(),
            UUID::class.java,
            claim.eventId,
        ).isNotEmpty()

        if (!exists) {
            return false
        }

        return jdbc.query(
            """
            SELECT 1
            FROM analysis_event_processing
            WHERE event_id = ?
              AND state = 'PROCESSING'
              AND claim_token = ?
              AND claim_expires_at > clock_timestamp()
            """.trimIndent(),
            { _, _ -> true },
            claim.eventId,
            claim.claimToken,
        ).isNotEmpty()
    }

    // Retrieve revision identities previously pinned to an event.

    private fun getPinnedRevisions(
        eventId: UUID,
    ): EffectiveRevisions? {

        return jdbc.query(
            """
            SELECT effective_owner_id,
                   effective_source_revision,
                   effective_config_revision
            FROM analysis_event_processing
            WHERE event_id = ?
            """.trimIndent(),
            { row, _ ->

                val ownerId =
                    row.getString("effective_owner_id")

                if (ownerId == null) {

                    null

                } else {

                    EffectiveRevisions(
                        ownerId = ownerId,
                        sourceRevision = row.getObject(
                            "effective_source_revision",
                            UUID::class.java,
                        ),
                        configRevision = row.getObject(
                            "effective_config_revision",
                            UUID::class.java,
                        ),
                    )
                }
            },
            eventId,
        ).singleOrNull()
    }

    // Validate revision combinations and event identity.

    private fun validPayload(
        event: AnalysisEvent,
    ): Boolean {

        if (event.userId.isBlank()) {
            return false
        }

        return when (event.type) {

            AnalysisEventType.FORMAT,
            AnalysisEventType.LINT ->
                (event.sourceRevision == null) ==
                        (event.configRevision == null)

            AnalysisEventType.TEST_EXECUTION ->
                event.configRevision == null
        }
    }

    // Produce a deterministic fingerprint of the event payload.

    private fun fingerprint(
        event: AnalysisEvent,
    ): String {

        val canonical = event.toFields()
            .toSortedMap()
            .entries
            .joinToString("") { (key, value) ->
                "${key.length}:$key${value.length}:$value"
            }

        val digest = MessageDigest
            .getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))

        return HexFormat.of().formatHex(digest)
    }
}