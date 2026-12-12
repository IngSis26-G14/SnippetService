package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

@Component
@ConditionalOnProperty(
    name = ["app.redis.consumer.enabled"],
    havingValue = "true",
)
class AnalysisEventConsumer(

    private val redisTemplate: StringRedisTemplate,
    private val eventProcessor: AnalysisEventProcessor,

    @Value("\${app.redis.streams.analysis}")
    private val streamName: String,

    @Value("\${app.redis.groups.analysis}")
    private val groupName: String,

    ) {

    private val logger =
        LoggerFactory.getLogger(
            AnalysisEventConsumer::class.java
        )

    private val consumerName =
        "snippet-worker-${UUID.randomUUID()}"

    @Scheduled(fixedDelay = 1000)
    fun consume() {

        val operations =
            redisTemplate.opsForStream<String, String>()

        val records = try {

            operations.read(

                Consumer.from(
                    groupName,
                    consumerName,
                ),

                StreamReadOptions.empty()
                    .count(10),

                StreamOffset.create(
                    streamName,
                    ReadOffset.lastConsumed(),
                ),
            )

        } catch (exception: Exception) {

            logger.error(
                "Could not read analysis stream",
                exception,
            )

            return
        }

        records.orEmpty().forEach { record ->

            try {

                val fields = record.value

                val event = AnalysisEvent(

                    eventId = UUID.fromString(
                        fields.getValue("eventId")
                    ),

                    type = AnalysisEventType.valueOf(
                        fields.getValue("type")
                    ),

                    snippetId = UUID.fromString(
                        fields.getValue("snippetId")
                    ),

                    userId = fields.getValue("userId"),

                    createdAt = Instant.parse(
                        fields.getValue("createdAt")
                    ),
                )

                eventProcessor.process(event)

                operations.acknowledge(
                    streamName,
                    groupName,
                    record.id,
                )

            } catch (exception: Exception) {

                logger.error(
                    "Failed to process record {}",
                    record.id.value,
                    exception,
                )
            }
        }
    }

    private fun process(
        event: AnalysisEvent,
    ) {

        logger.info(
            "Received analysis event: eventId={}, type={}, snippetId={}",
            event.eventId,
            event.type,
            event.snippetId,
        )

        // Actual operation will be implemented
        // in the next milestone.
    }
}