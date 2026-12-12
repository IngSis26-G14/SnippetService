package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Component

@Component
class AnalysisEventPublisher(

    private val redisTemplate: StringRedisTemplate,

    @Value("\${app.redis.streams.analysis}")
    private val streamName: String,

    ) {

    private val logger =
        LoggerFactory.getLogger(
            AnalysisEventPublisher::class.java
        )

    fun publish(
        event: AnalysisEvent,
    ): RecordId {

        val fields = mapOf(

            "eventId" to event.eventId.toString(),

            "type" to event.type.name,

            "snippetId" to event.snippetId.toString(),

            "userId" to event.userId,

            "createdAt" to event.createdAt.toString(),
        )

        val recordId = redisTemplate
            .opsForStream<String, String>()
            .add(streamName, fields)

            ?: throw IllegalStateException(
                "Redis did not return a record ID"
            )

        logger.info(
            "Published analysis event: eventId={}, type={}, recordId={}",
            event.eventId,
            event.type,
            recordId.value,
        )

        return recordId
    }
}