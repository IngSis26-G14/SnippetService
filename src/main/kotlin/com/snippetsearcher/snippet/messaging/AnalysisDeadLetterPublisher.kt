package com.snippetsearcher.snippet.messaging

import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript

class AnalysisDeadLetterPublisher(
    private val redisTemplate: StringRedisTemplate,
) {

    private val publishScript = DefaultRedisScript(
        """
        local pending = redis.call(
            'XPENDING',
            KEYS[1],
            ARGV[1],
            ARGV[2],
            ARGV[2],
            1
        )

        if #pending == 0 then
            return 0
        end

        local entries = redis.call(
            'XRANGE',
            KEYS[1],
            ARGV[2],
            ARGV[2]
        )

        local values = {
            'originalStream', KEYS[1],
            'originalGroup', ARGV[1],
            'originalRecordId', ARGV[2],
            'reason', ARGV[3]
        }

        if #entries > 0 then

            local fields = entries[1][2]

            for i = 1, #fields, 2 do

                table.insert(
                    values,
                    'payload:' .. fields[i]
                )

                table.insert(
                    values,
                    fields[i + 1]
                )
            end

        else

            table.insert(values, 'payloadMissing')
            table.insert(values, 'true')
        end

        redis.call(
            'XADD',
            KEYS[2],
            '*',
            unpack(values)
        )

        return redis.call(
            'XACK',
            KEYS[1],
            ARGV[1],
            ARGV[2]
        )
        """.trimIndent(),
        Long::class.javaObjectType,
    )

    fun publishAndAcknowledge(
        streamName: String,
        groupName: String,
        deadLetterStream: String,
        recordId: RecordId,
        reason: String,
    ): Boolean {

        require(streamName != deadLetterStream)

        require(
            reason.matches(
                Regex("[A-Z0-9_]{1,100}")
            )
        )

        val acknowledged = checkNotNull(
            redisTemplate.execute(
                publishScript,
                listOf(
                    streamName,
                    deadLetterStream,
                ),
                groupName,
                recordId.value,
                reason,
            )
        )

        return acknowledged == 1L
    }
}