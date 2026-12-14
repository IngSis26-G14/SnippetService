package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisEventPublisher
import org.junit.jupiter.api.Test
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import java.util.UUID
import kotlin.test.assertEquals

@Testcontainers
class AnalysisEventRedisPublisherTests {
    @Test
    fun publisherWritesRevisionFieldsToARealRedisStream() {
        val factory = LettuceConnectionFactory(redis.host, redis.getMappedPort(6379))
        factory.afterPropertiesSet()
        try {
            val template = StringRedisTemplate(factory)
            template.afterPropertiesSet()
            val stream = "outbox-test-${UUID.randomUUID()}"
            val event = AnalysisEvent(
                type = AnalysisEventType.FORMAT, snippetId = UUID.randomUUID(), userId = "owner",
                sourceRevision = UUID.randomUUID(), configRevision = UUID.randomUUID(),
            )
            val recordId = AnalysisEventPublisher(template, stream).publish(event)
            val record = template.opsForStream<String, String>().range(stream, Range.unbounded<String>())!!.single()
            assertEquals(recordId, record.id)
            assertEquals(event.toFields(), record.value)
            assertEquals(event, AnalysisEvent.fromFields(record.value))
        } finally {
            factory.destroy()
        }
    }

    companion object {
        @Container @JvmField
        val redis = GenericContainer<Nothing>(DockerImageName.parse("redis:7-alpine"))
            .apply { withExposedPorts(6379) }
    }
}
