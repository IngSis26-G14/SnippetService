package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisProcessingRepository
import com.snippetsearcher.snippet.messaging.EffectiveRevisions
import com.snippetsearcher.snippet.messaging.ProcessingClaim
import com.snippetsearcher.snippet.messaging.TerminalProcessingState
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class BackgroundAnalysisPersistenceService(
    private val processing: AnalysisProcessingRepository,
    private val analysisProcessor: AnalysisProcessor,
    private val testPersistenceService: TestPersistenceService,
    private val jdbc: JdbcTemplate,
) {

    @Transactional
    fun completeFormatting(
        claim: ProcessingClaim,
        computed: ComputedFormatting,
    ) {

        check(computed.response.success) {
            "Background formatting was unsuccessful"
        }

        requireIdentity(
            claim = claim,
            type = AnalysisEventType.FORMAT,
            snippetId = computed.snippetId,
        )

        requirePinnedRevisions(
            claim,
            EffectiveRevisions(
                ownerId = computed.configSnapshot.ownerId,
                sourceRevision = computed.sourceRevision,
                configRevision = computed.configSnapshot.revision,
            ),
        )

        analysisProcessor.persistFormatting(computed)

        processing.complete(
            claim,
            TerminalProcessingState.COMPLETED,
        )
    }

    @Transactional
    fun completeLinting(
        claim: ProcessingClaim,
        computed: ComputedLinting,
    ) {

        check(computed.response.success) {
            "Background linting was unsuccessful"
        }

        requireIdentity(
            claim = claim,
            type = AnalysisEventType.LINT,
            snippetId = computed.snippetId,
        )

        requirePinnedRevisions(
            claim,
            EffectiveRevisions(
                ownerId = computed.configSnapshot.ownerId,
                sourceRevision = computed.sourceRevision,
                configRevision = computed.configSnapshot.revision,
            ),
        )

        analysisProcessor.persistLinting(computed)

        processing.complete(
            claim,
            TerminalProcessingState.COMPLETED,
        )
    }

    @Transactional
    fun completeTests(
        claim: ProcessingClaim,
        ownerId: String,
        batch: ComputedTestBatch,
    ) {

        requireIdentity(
            claim = claim,
            type = AnalysisEventType.TEST_EXECUTION,
            snippetId = batch.snippetId,
        )

        requirePinnedRevisions(
            claim,
            EffectiveRevisions(
                ownerId = ownerId,
                sourceRevision = batch.sourceRevision,
                configRevision = null,
            ),
        )

        testPersistenceService.completeBackgroundExecution(
            claim = claim,
            ownerId = ownerId,
            batch = batch,
        )
    }

    @Transactional
    fun completeSkipped(
        claim: ProcessingClaim,
        event: AnalysisEvent,
        reason: String,
    ) {

        check(claim.eventId == event.eventId) {
            "Processing claim does not belong to event"
        }

        requireIdentity(
            claim = claim,
            type = event.type,
            snippetId = event.snippetId,
        )

        processing.complete(
            claim,
            TerminalProcessingState.SKIPPED,
            reason,
        )
    }

    private fun requireIdentity(
        claim: ProcessingClaim,
        type: AnalysisEventType,
        snippetId: UUID,
    ) {

        processing.requireValidClaim(claim)

        val matches = jdbc.queryForObject(
            """
            SELECT count(*)
            FROM analysis_event_processing
            WHERE event_id = ?
              AND event_type = ?
              AND snippet_id = ?
            """.trimIndent(),
            Int::class.java,
            claim.eventId,
            type.name,
            snippetId,
        )

        check(matches == 1) {
            "Processing claim does not match operation identity"
        }
    }

    private fun requirePinnedRevisions(
        claim: ProcessingClaim,
        revisions: EffectiveRevisions,
    ) {

        val matches = jdbc.queryForObject(
            """
            SELECT count(*)
            FROM analysis_event_processing
            WHERE event_id = ?
              AND effective_owner_id = ?
              AND effective_source_revision = ?
              AND effective_config_revision
                  IS NOT DISTINCT FROM ?
            """.trimIndent(),
            Int::class.java,
            claim.eventId,
            revisions.ownerId,
            revisions.sourceRevision,
            revisions.configRevision,
        )

        check(matches == 1) {
            "Computed result does not match pinned revisions"
        }
    }
}