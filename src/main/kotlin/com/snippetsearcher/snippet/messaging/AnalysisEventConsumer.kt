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

    @Value("\${app.redis.streams.dead-letter:snippet-analysis-dead-letter}")
    private val deadLetterStream: String =
        "$streamName-dead-letter",

    @Value("\${app.redis.recovery.min-idle-ms:60000}")
    private val minIdleMillis: Long = 60_000,

    @Value("\${app.redis.recovery.batch-size:10}")
    private val recoveryBatchSize: Int = 10,

    ) {

    private val logger =
        LoggerFactory.getLogger(javaClass)

    private val consumerName =
        "snippet-worker-${UUID.randomUUID()}"

    private val recovery =
        AnalysisStreamRecovery(redisTemplate)

    private val deadLetters =
        AnalysisDeadLetterPublisher(redisTemplate)

    private var recoveryCursor = "0-0"

    init {

        require(streamName != deadLetterStream)

        require(minIdleMillis in 1..86_400_000)

        require(recoveryBatchSize in 1..100)
    }

    @Scheduled(fixedDelay = 1000)
    fun consume() {

        // Recover a bounded page of abandoned messages.

        recoverPending()

        // Also continue receiving new messages.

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

    // Recover one bounded page per scheduled invocation.

    fun recoverPending() {

        val page = try {

            recovery.recover(
                streamName = streamName,
                groupName = groupName,
                consumerName = consumerName,
                minIdleMillis = minIdleMillis,
                cursor = recoveryCursor,
                batchSize = recoveryBatchSize,
            )

        } catch (failure: Exception) {

            logger.warn(
                "Could not recover pending messages: {}",
                failure.javaClass.simpleName,
            )

            return
        }

        // Redis returns 0-0 when the scan is complete.

        recoveryCursor = page.nextCursor

        page.deletedIds.forEach { id ->

            logger.error(
                "Pending analysis record {} no longer exists in stream {}",
                id,
                streamName,
            )
        }

        page.records.forEach { record ->

            processRecord(
                record = record,
                recovered = true,
            )
        }
    }

    fun processRecord(
        record: MapRecord<String, String, String>,
        recovered: Boolean = false,
    ) {

        try {

            require(record.stream == streamName)

            val event = try {

                AnalysisEvent.fromFields(
                    record.value,
                )

            } catch (failure: Exception) {

                handleInvalidRecord(
                    record,
                    recovered,
                    "MALFORMED_EVENT",
                )

                return
            }

            val outcome = eventProcessor.process(event)

            when (outcome) {

                ProcessingOutcome.COMPLETED,
                ProcessingOutcome.ALREADY_TERMINAL,
                ProcessingOutcome.SKIPPED -> {

                    val operations =
                        redisTemplate.opsForStream<String, String>()

                    operations.acknowledge(
                        streamName,
                        groupName,
                        record.id,
                    )
                }

                ProcessingOutcome.FAILED -> {

                    moveToDeadLetter(
                        record,
                        "ATTEMPTS_EXHAUSTED",
                    )
                }

                ProcessingOutcome.INVALID_PAYLOAD -> {

                    handleInvalidRecord(
                        record,
                        recovered,
                        "INVALID_PAYLOAD",
                    )
                }

                ProcessingOutcome.BUSY,
                ProcessingOutcome.RETRYABLE -> {

                    logger.warn(
                        "Record {} remains pending: {}",
                        record.id.value,
                        outcome,
                    )
                }
            }

        } catch (failure: Exception) {

            logger.warn(
                "Record {} remains recoverable: {}",
                record.id.value,
                failure.javaClass.simpleName,
            )
        }
    }

    private fun handleInvalidRecord(
        record: MapRecord<String, String, String>,
        recovered: Boolean,
        reason: String,
    ) {

        if (recovered) {

            moveToDeadLetter(
                record,
                reason,
            )

        } else {

            logger.warn(
                "Invalid record {} left pending for recovery: {}",
                record.id.value,
                reason,
            )
        }
    }

    private fun moveToDeadLetter(
        record: MapRecord<String, String, String>,
        reason: String,
    ) {

        val moved = deadLetters.publishAndAcknowledge(
            streamName = streamName,
            groupName = groupName,
            deadLetterStream = deadLetterStream,
            recordId = record.id,
            reason = reason,
        )

        if (moved) {

            logger.warn(
                "Record {} transferred to dead-letter stream: {}",
                record.id.value,
                reason,
            )
        }
    }
}