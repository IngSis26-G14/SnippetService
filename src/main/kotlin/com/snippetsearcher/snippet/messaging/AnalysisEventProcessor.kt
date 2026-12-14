package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.service.AnalysisConfigSnapshot
import com.snippetsearcher.snippet.service.AnalysisProcessor
import com.snippetsearcher.snippet.service.BackgroundAnalysisPersistenceService
import com.snippetsearcher.snippet.service.BackgroundTestProcessor
import com.snippetsearcher.snippet.service.OwnershipLifecycle
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager

enum class ProcessingOutcome(
    val acknowledge: Boolean,
) {

    COMPLETED(true),

    ALREADY_TERMINAL(true),

    SKIPPED(true),

    BUSY(false),

    RETRYABLE(false),

    INVALID_PAYLOAD(false),

    FAILED(false),
}

@Component
class AnalysisEventProcessor(
    private val snippetRepository: SnippetRepository,
    private val analysisProcessor: AnalysisProcessor,
    private val lifecycle: OwnershipLifecycle,
    private val backgroundTestProcessor: BackgroundTestProcessor,
    private val configService: AnalysisConfigService,
    private val processing: AnalysisProcessingRepository,
    private val persistence: BackgroundAnalysisPersistenceService,

    @Value("\${app.analysis.processing.lease-ms:60000}")
    private val leaseMillis: Long,

    @Value("\${app.analysis.processing.max-attempts:5}")
    private val maxAttempts: Int = 5,
) {

    private val logger =
        LoggerFactory.getLogger(javaClass)

    init {

        require(maxAttempts in 1..100) {
            "Maximum processing attempts must be between 1 and 100"
        }

        require(leaseMillis in 60_000..3_600_000) {
            "Analysis processing lease must be between 60 seconds and 1 hour"
        }
    }

    private data class ActiveSnapshot(
        val snippet: Snippet,
        val ownerId: String,
        val config: AnalysisConfigSnapshot?,
    ) {

        fun revisions(): EffectiveRevisions {

            return EffectiveRevisions(
                ownerId = ownerId,
                sourceRevision = snippet.sourceRevision,
                configRevision = config?.revision,
            )
        }
    }

    // The orchestrator must not run inside a database transaction.

    fun process(
        event: AnalysisEvent,
    ): ProcessingOutcome {

        check(
            !TransactionSynchronizationManager
                .isActualTransactionActive() &&
                    !TransactionSynchronizationManager
                        .isSynchronizationActive()
        ) {
            "Analysis event processing must run outside a transactional scope"
        }

        return when (
            val result = processing.claim(
                event,
                leaseMillis,
                maxAttempts,
            )
        ) {

            is ClaimResult.Acquired ->
                processClaim(event, result.claim)

            ClaimResult.Terminal ->
                ProcessingOutcome.ALREADY_TERMINAL

            ClaimResult.Busy ->
                ProcessingOutcome.BUSY

            ClaimResult.InvalidPayload ->
                ProcessingOutcome.INVALID_PAYLOAD

            ClaimResult.Exhausted ->
                ProcessingOutcome.FAILED
        }
    }

    private fun processClaim(
        event: AnalysisEvent,
        claim: ProcessingClaim,
    ): ProcessingOutcome {

        var expected: EffectiveRevisions? = null

        try {

            // 1. Resolve the current trusted snippet snapshot.

            val snapshot = loadSnapshot(event)
                ?: return skip(
                    event,
                    claim,
                    "SNIPPET_UNAVAILABLE",
                )

            // 2. Establish the expected revision identities.
            //
            // New events provide explicit revisions.
            // Legacy events capture the current revisions once.

            val proposed = EffectiveRevisions(
                ownerId = snapshot.ownerId,

                sourceRevision =
                    event.sourceRevision
                        ?: snapshot.snippet.sourceRevision,

                configRevision =
                    event.configRevision
                        ?: snapshot.config?.revision,
            )

            val pinned = processing.pinRevisions(
                claim,
                proposed,
            )

            expected = pinned

            // Explicit revision identities must never be replaced.

            check(
                event.sourceRevision == null ||
                        pinned.sourceRevision == event.sourceRevision
            ) {
                "Pinned source revision contradicts event"
            }

            check(
                event.configRevision == null ||
                        pinned.configRevision == event.configRevision
            ) {
                "Pinned configuration revision contradicts event"
            }

            // 3. Reject obsolete events before remote computation.

            val obsoleteReason = revisionMismatch(
                pinned,
                snapshot,
            )

            if (obsoleteReason != null) {

                return skip(
                    event,
                    claim,
                    obsoleteReason,
                )
            }

            // 4. Ensure the claim has sufficient remaining time.

            renewOrThrow(claim)

            // 5. Compute and persist the appropriate result.

            when (event.type) {

                AnalysisEventType.FORMAT -> {

                    val computed =
                        analysisProcessor.computeFormatting(
                            snippet = snapshot.snippet,
                            config = requireNotNull(
                                snapshot.config
                            ),
                        )

                    check(computed.response.success) {
                        "Background formatting failed"
                    }

                    renewOrThrow(claim)

                    persistence.completeFormatting(
                        claim,
                        computed,
                    )
                }

                AnalysisEventType.LINT -> {

                    val computed =
                        analysisProcessor.computeLinting(
                            snippet = snapshot.snippet,
                            config = requireNotNull(
                                snapshot.config
                            ),
                        )

                    check(computed.response.success) {
                        "Background linting failed"
                    }

                    renewOrThrow(claim)

                    persistence.completeLinting(
                        claim,
                        computed,
                    )
                }

                AnalysisEventType.TEST_EXECUTION -> {

                    val batch =
                        backgroundTestProcessor.computeAll(
                            snapshot.snippet
                        ) {

                            renewOrThrow(claim)
                        }

                    renewOrThrow(claim)

                    persistence.completeTests(
                        claim = claim,
                        ownerId = snapshot.ownerId,
                        batch = batch,
                    )
                }
            }

            logger.info(
                "Completed analysis event: {}",
                event.eventId,
            )

            return ProcessingOutcome.COMPLETED

        } catch (failure: Exception) {

            // An obsolete worker must never complete an event.

            if (failure is LostProcessingClaim) {

                logger.warn(
                    "Lost processing claim for event {}",
                    event.eventId,
                )

                return ProcessingOutcome.RETRYABLE
            }

            // A persistence conflict may indicate that revisions
            // changed while the remote computation was running.
            //
            // Check authoritative state after the failed transaction
            // has rolled back.

            val expectedRevisions = expected

            if (expectedRevisions != null) {

                try {

                    val reason = currentObsoleteReason(
                        event,
                        expectedRevisions,
                    )

                    if (reason != null) {

                        return skip(
                            event,
                            claim,
                            reason,
                        )
                    }

                } catch (verificationFailure: Exception) {

                    logger.warn(
                        "Could not verify obsolete event {}: {}",
                        event.eventId,
                        verificationFailure.javaClass.simpleName,
                    )
                }
            }

            // Other failures remain recoverable.

            try {

                processing.release(
                    claim,
                    failure,
                )

            } catch (releaseFailure: Exception) {

                logger.warn(
                    "Could not release processing claim for {}: {}",
                    event.eventId,
                    releaseFailure.javaClass.simpleName,
                )
            }

            logger.warn(
                "Analysis event {} remains retryable: {}",
                event.eventId,
                failure.javaClass.simpleName,
            )

            return ProcessingOutcome.RETRYABLE
        }
    }

    // Resolve ownership from the durable lifecycle.
    // Never select configuration using event.userId.

    private fun loadSnapshot(
        event: AnalysisEvent,
    ): ActiveSnapshot? {

        val record = lifecycle.get(
            event.snippetId,
        )

        if (record == null) {

            check(
                !snippetRepository.existsById(
                    event.snippetId
                )
            ) {
                "Snippet exists without ownership lifecycle"
            }

            return null
        }

        when (record.state) {

            "DELETED",
            "PENDING_DELETION" ->
                return null

            "UNRESOLVED",
            "PENDING_REGISTRATION" ->
                error("Snippet ownership is not ready")

            "ACTIVE" ->
                Unit

            else ->
                error("Unexpected ownership lifecycle state")
        }

        val ownerId = requireNotNull(
            record.owner,
        )

        val snippet = snippetRepository
            .findByIdWithLanguage(event.snippetId)
            ?: error(
                "Active snippet metadata is missing"
            )

        val config = when (event.type) {

            AnalysisEventType.FORMAT ->
                configService.getFormatSnapshot(ownerId)

            AnalysisEventType.LINT ->
                configService.getLintSnapshot(ownerId)

            AnalysisEventType.TEST_EXECUTION ->
                null
        }

        return ActiveSnapshot(
            snippet = snippet,
            ownerId = ownerId,
            config = config,
        )
    }

    // Compare current state with immutable event revisions.

    private fun revisionMismatch(
        expected: EffectiveRevisions,
        snapshot: ActiveSnapshot,
    ): String? {

        val current = snapshot.revisions()

        check(expected.ownerId == current.ownerId) {
            "Trusted snippet owner contradicts pinned owner"
        }

        if (
            expected.sourceRevision !=
            current.sourceRevision
        ) {

            return "OBSOLETE_SOURCE"
        }

        if (
            expected.configRevision !=
            current.configRevision
        ) {

            return "OBSOLETE_CONFIGURATION"
        }

        return null
    }

    private fun currentObsoleteReason(
        event: AnalysisEvent,
        expected: EffectiveRevisions,
    ): String? {

        val current = loadSnapshot(event)
            ?: return "SNIPPET_UNAVAILABLE"

        return revisionMismatch(
            expected,
            current,
        )
    }

    private fun renewOrThrow(
        claim: ProcessingClaim,
    ) {

        if (!processing.renew(claim, leaseMillis)) {

            throw LostProcessingClaim(
                claim.eventId,
            )
        }
    }

    private fun skip(
        event: AnalysisEvent,
        claim: ProcessingClaim,
        reason: String,
    ): ProcessingOutcome {

        persistence.completeSkipped(
            claim = claim,
            event = event,
            reason = reason,
        )

        logger.info(
            "Skipped analysis event {}: {}",
            event.eventId,
            reason,
        )

        return ProcessingOutcome.SKIPPED
    }
}