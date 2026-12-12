package com.snippetsearcher.snippet.events

import java.time.Instant
import java.util.UUID

data class AnalysisEvent(

    val eventId: UUID = UUID.randomUUID(),

    val type: AnalysisEventType,

    val snippetId: UUID,

    val userId: String,

    val createdAt: Instant = Instant.now(),
)