package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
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
        LoggerFactory.getLogger(javaClass)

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

        } catch (failure: Exception) {

            logger.error(
                "Could not read analysis stream",
                failure,
            )

            return
        }

        records.orEmpty().forEach { record ->

            processRecord(record)
        }
    }

    // Shared message-processing entry point.
    // V10 can reuse this for recovered pending messages.

    fun processRecord(
        record: MapRecord<String, String, String>,
    ) {

        try {

            // 1. Deserialize the logical event.

            val event = AnalysisEvent.fromFields(
                record.value,
            )

            // 2. Execute the durable processing workflow.

            val outcome = eventProcessor.process(
                event,
            )

            // 3. Acknowledge only durable terminal outcomes.

            if (outcome.acknowledge) {

                val operations =
                    redisTemplate.opsForStream<String, String>()

                operations.acknowledge(
                    streamName,
                    groupName,
                    record.id,
                )

                logger.info(
                    "Acknowledged record {} for event {}: {}",
                    record.id.value,
                    event.eventId,
                    outcome,
                )

            } else {

                logger.warn(
                    "Leaving record {} pending for event {}: {}",
                    record.id.value,
                    event.eventId,
                    outcome,
                )
            }

        } catch (failure: Exception) {

            // Deserialization failures, processing failures and
            // failed acknowledgments remain recoverable.

            logger.warn(
                "Record {} remains unacknowledged: {}",
                record.id.value,
                failure.javaClass.simpleName,
            )
        }
    }
}