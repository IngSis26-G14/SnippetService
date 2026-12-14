package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisOutboxRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class ProducerRevisions(
    val formatRevision: UUID,
    val lintRevision: UUID,
)

@Service
class AnalysisEventProducer(
    private val outbox: AnalysisOutboxRepository,
    private val jdbc: JdbcTemplate,

    @Value("\${app.analysis.producers.enabled:false}")
    val enabled: Boolean,
) {

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueActivation(
        snippetId: UUID,
        ownerId: String,
        revisions: ProducerRevisions,
    ) {

        if (!enabled) return

        val sourceRevision = jdbc.queryForObject(
            """
            SELECT source_revision
            FROM snippet
            WHERE id = ?
            """.trimIndent(),
            UUID::class.java,
            snippetId,
        ) ?: error("Activated snippet metadata is missing")

        enqueueAnalysis(
            snippetId = snippetId,
            ownerId = ownerId,
            sourceRevision = sourceRevision,
            revisions = revisions,
            includeTests = false,
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueSourceChange(
        snippetId: UUID,
        ownerId: String,
        sourceRevision: UUID,
        revisions: ProducerRevisions,
    ) {

        if (!enabled) return

        enqueueAnalysis(
            snippetId = snippetId,
            ownerId = ownerId,
            sourceRevision = sourceRevision,
            revisions = revisions,
            includeTests = true,
        )
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueueConfigChange(
        ownerId: String,
        type: AnalysisEventType,
        configRevision: UUID,
    ) {

        require(
            type == AnalysisEventType.FORMAT ||
                    type == AnalysisEventType.LINT
        )

        if (!enabled) return

        // Only active snippets belonging to this owner.

        val snippets = jdbc.query(
            """
            SELECT s.id, s.source_revision
            FROM snippet s
            JOIN snippet_ownership_lifecycle o
                ON o.snippet_id = s.id
            WHERE o.owner_id = ?
              AND o.state = 'ACTIVE'
            ORDER BY s.id
            """.trimIndent(),
            { row, _ ->
                row.getObject(
                    "id",
                    UUID::class.java,
                ) to row.getObject(
                    "source_revision",
                    UUID::class.java,
                )
            },
            ownerId,
        )

        snippets.forEach { (snippetId, sourceRevision) ->

            enqueue(
                type = type,
                snippetId = snippetId,
                ownerId = ownerId,
                sourceRevision = sourceRevision,
                configRevision = configRevision,
            )
        }
    }

    private fun enqueueAnalysis(
        snippetId: UUID,
        ownerId: String,
        sourceRevision: UUID,
        revisions: ProducerRevisions,
        includeTests: Boolean,
    ) {

        enqueue(
            type = AnalysisEventType.FORMAT,
            snippetId = snippetId,
            ownerId = ownerId,
            sourceRevision = sourceRevision,
            configRevision = revisions.formatRevision,
        )

        enqueue(
            type = AnalysisEventType.LINT,
            snippetId = snippetId,
            ownerId = ownerId,
            sourceRevision = sourceRevision,
            configRevision = revisions.lintRevision,
        )

        if (includeTests) {

            enqueue(
                type = AnalysisEventType.TEST_EXECUTION,
                snippetId = snippetId,
                ownerId = ownerId,
                sourceRevision = sourceRevision,
                configRevision = null,
            )
        }
    }

    private fun enqueue(
        type: AnalysisEventType,
        snippetId: UUID,
        ownerId: String,
        sourceRevision: UUID,
        configRevision: UUID?,
    ) {

        outbox.enqueue(
            AnalysisEvent(
                type = type,
                snippetId = snippetId,
                userId = ownerId,
                sourceRevision = sourceRevision,
                configRevision = configRevision,
            )
        )
    }
}