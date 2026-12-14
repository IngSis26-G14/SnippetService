package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AuthServiceClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["app.ownership.reconciliation.enabled"], havingValue = "true", matchIfMissing = true)
class OwnershipReconciler(
    private val lifecycle: OwnershipLifecycle,
    private val auth: AuthServiceClient,
    @Value("\${app.ownership.reconciliation.batch-size:25}") private val batchSize: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${app.ownership.reconciliation.interval-ms:5000}")
    fun reconcile() {
        lifecycle.eligible(batchSize.coerceIn(1, 100)).forEach { record ->
            try {
                when (record.state) {
                    "UNRESOLVED" -> auth.getSnippetOwner(record.id)?.let {
                        lifecycle.resolve(record.id, it)
                    } ?: error("Owner unavailable")
                    "PENDING_REGISTRATION" -> {
                        auth.registerSnippet(record.id, record.owner!!)
                        lifecycle.activate(record.id, record.owner)
                    }
                    "PENDING_DELETION" -> {
                        auth.unregisterSnippet(record.id, record.owner!!)
                        lifecycle.deleted(record.id, record.owner)
                    }
                }
            } catch (exception: Exception) {
                logger.warn("Ownership reconciliation failed for {} in {}", record.id, record.state)
                try {
                    lifecycle.fail(record, exception)
                } catch (recordingFailure: Exception) {
                    logger.warn("Could not record ownership retry for {}", record.id, recordingFailure)
                }
            }
        }
    }
}
