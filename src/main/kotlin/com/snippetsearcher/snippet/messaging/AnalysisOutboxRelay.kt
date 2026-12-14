package com.snippetsearcher.snippet.messaging

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["app.outbox.enabled"], havingValue = "true", matchIfMissing = true)
class AnalysisOutboxRelay(
    private val outbox: AnalysisOutboxRepository,
    private val publisher: AnalysisEventPublisher,
    @Value("\${app.outbox.batch-size:25}") private val batchSize: Int,
    @Value("\${app.outbox.claim-lease-ms:30000}") private val claimLeaseMillis: Long,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(claimLeaseMillis in 10_000..3_600_000) {
            "Outbox claim lease must be at least 10 seconds and at most 1 hour"
        }
    }

    @Scheduled(fixedDelayString = "\${app.outbox.interval-ms:5000}")
    fun relay() {
        repeat(batchSize.coerceIn(1, 100)) {
            val claim = outbox.claim(1, claimLeaseMillis).singleOrNull() ?: return
            try {
                publisher.publish(claim.event)
                if (!outbox.markPublished(claim)) {
                    logger.warn("Outbox claim expired before publication was finalized: {}", claim.event.eventId)
                }
            } catch (failure: Exception) {
                logger.warn("Outbox publication failed for {}", claim.event.eventId)
                try {
                    outbox.fail(claim, failure)
                } catch (recordingFailure: Exception) {
                    logger.warn("Could not record outbox retry for {}", claim.event.eventId, recordingFailure)
                }
            }
        }
    }
}
