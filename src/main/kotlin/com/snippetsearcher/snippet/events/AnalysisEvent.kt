package com.snippetsearcher.snippet.events

import java.time.Instant
import java.util.UUID

data class AnalysisEvent(

    val eventId: UUID = UUID.randomUUID(),

    val type: AnalysisEventType,

    val snippetId: UUID,

    val userId: String,

    val createdAt: Instant = Instant.now(),
    val sourceRevision: UUID? = null,

    val configRevision: UUID? = null,
) {
    fun toFields(): Map<String, String> = buildMap {
        put("eventId", eventId.toString())
        put("type", type.name)
        put("snippetId", snippetId.toString())
        put("userId", userId)
        put("createdAt", createdAt.toString())
        sourceRevision?.let { put("sourceRevision", it.toString()) }
        configRevision?.let { put("configRevision", it.toString()) }
    }

    companion object {
        fun fromFields(fields: Map<String, String>): AnalysisEvent = AnalysisEvent(
            eventId = UUID.fromString(fields.getValue("eventId")),
            type = AnalysisEventType.valueOf(fields.getValue("type")),
            snippetId = UUID.fromString(fields.getValue("snippetId")),
            userId = fields.getValue("userId"),
            createdAt = Instant.parse(fields.getValue("createdAt")),
            sourceRevision = fields["sourceRevision"]?.let(UUID::fromString),
            configRevision = fields["configRevision"]?.let(UUID::fromString),
        )
    }
}
