package com.snippetsearcher.snippet.messaging

import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript

data class RecoveredAnalysisPage(
    val nextCursor: String,
    val records: List<MapRecord<String, String, String>>,
    val deletedIds: List<String>,
)

class AnalysisStreamRecovery(
    private val redisTemplate: StringRedisTemplate,
) {

    private val claimScript = DefaultRedisScript(
        """
        return redis.call(
            'XAUTOCLAIM',
            KEYS[1],
            ARGV[1],
            ARGV[2],
            ARGV[3],
            ARGV[4],
            'COUNT',
            ARGV[5]
        )
        """.trimIndent(),
        List::class.java,
    )

    fun recover(
        streamName: String,
        groupName: String,
        consumerName: String,
        minIdleMillis: Long,
        cursor: String,
        batchSize: Int,
    ): RecoveredAnalysisPage {

        require(minIdleMillis > 0)
        require(batchSize in 1..100)

        val response = checkNotNull(
            redisTemplate.execute(
                claimScript,
                listOf(streamName),
                groupName,
                consumerName,
                minIdleMillis.toString(),
                cursor,
                batchSize.toString(),
            )
        ) {
            "Missing XAUTOCLAIM response"
        }

        require(response.size >= 2) {
            "Invalid XAUTOCLAIM response"
        }

        val nextCursor = asString(response[0])

        val entries = response[1] as List<*>

        val records = entries.map { entry ->

            val parts = entry as List<*>

            val recordId = asString(parts[0])

            val rawFields = parts[1] as List<*>

            require(rawFields.size % 2 == 0) {
                "Invalid stream record fields"
            }

            val fields = rawFields
                .chunked(2)
                .associate { pair ->
                    asString(pair[0]) to asString(pair[1])
                }

            MapRecord.create(
                streamName,
                fields,
            ).withId(
                RecordId.of(recordId)
            )
        }

        val deletedIds =
            (response.getOrNull(2) as? List<*>)
                .orEmpty()
                .map(::asString)

        return RecoveredAnalysisPage(
            nextCursor = nextCursor,
            records = records,
            deletedIds = deletedIds,
        )
    }

    private fun asString(value: Any?): String {

        return when (value) {

            is String ->
                value

            is ByteArray ->
                value.toString(Charsets.UTF_8)

            else ->
                error("Unexpected Redis response type")
        }
    }
}