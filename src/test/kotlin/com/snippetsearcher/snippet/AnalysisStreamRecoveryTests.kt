package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisDeadLetterPublisher
import com.snippetsearcher.snippet.messaging.AnalysisEventConsumer
import com.snippetsearcher.snippet.messaging.AnalysisEventProcessor
import com.snippetsearcher.snippet.messaging.AnalysisProcessingRepository
import com.snippetsearcher.snippet.messaging.AnalysisStreamRecovery
import com.snippetsearcher.snippet.messaging.ClaimResult
import com.snippetsearcher.snippet.messaging.ProcessingOutcome
import com.snippetsearcher.snippet.messaging.TerminalProcessingState
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.SnippetService
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.MapRecord
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Testcontainers
@SpringBootTest(
    properties = [
        "spring.config.import=",
        "app.redis.consumer.enabled=false",
        "app.ownership.reconciliation.enabled=false",
        "app.outbox.enabled=false",
        "app.analysis.processing.max-attempts=2",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.invalid/",
        "spring.security.oauth2.resourceserver.jwt.audiences=test",
        "auth0.claims-namespace=test",
        "services.asset.base-url=http://localhost.invalid",
        "services.auth.base-url=http://localhost.invalid",
        "services.printscript.base-url=http://localhost.invalid",
        "services.api-key=test-only",
    ]
)
class AnalysisStreamRecoveryTests {

    @Autowired
    lateinit var redisTemplate: StringRedisTemplate

    @Autowired
    lateinit var processor: AnalysisEventProcessor

    @Autowired
    lateinit var processing: AnalysisProcessingRepository

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    lateinit var snippetService: SnippetService

    @Autowired
    lateinit var snippets: SnippetRepository

    @MockitoBean
    lateinit var auth: AuthServiceClient

    @MockitoBean
    lateinit var engine: PrintScriptServiceClient

    @MockitoSpyBean
    lateinit var assets: AssetServiceClient

    private val operations
        get() = redisTemplate.opsForStream<String, String>()

    private data class StreamFixture(
        val stream: String,
        val group: String,
        val deadLetter: String,
        val records: List<MapRecord<String, String, String>>,
    )

    // TEST 1: Recover an abandoned message and continue
    // consuming newly published messages.

    @Test
    fun recoversAbandonedMessagesAndContinuesNewConsumption() {

        val abandoned = newEvent()
        val fresh = newEvent()

        val fixture = pendingStream(
            listOf(abandoned.toFields())
        )

        markIdle(fixture)

        operations.add(
            fixture.stream,
            fresh.toFields(),
        )

        consumer(fixture).consume()

        assertEquals(
            0L,
            pendingCount(fixture),
        )

        assertEquals(
            "SKIPPED",
            stateOf(abandoned.eventId),
        )

        assertEquals(
            "SKIPPED",
            stateOf(fresh.eventId),
        )

        assertEquals(
            0,
            deadLetters(fixture).size,
        )
    }

    // TEST 2: Recover multiple bounded pages using
    // the continuation cursor returned by Redis.

    @Test
    fun recoveryCursorTraversesAllPendingRecords() {

        val events = List(5) { newEvent() }

        val fixture = pendingStream(
            events.map { it.toFields() }
        )

        markIdle(fixture)

        val recovery = AnalysisStreamRecovery(
            redisTemplate
        )

        var cursor = "0-0"

        val recovered = mutableListOf<String>()

        var pages = 0

        do {

            val page = recovery.recover(
                streamName = fixture.stream,
                groupName = fixture.group,
                consumerName = "recovery-worker",
                minIdleMillis = 60_000,
                cursor = cursor,
                batchSize = 2,
            )

            assertTrue(
                page.records.size <= 2
            )

            assertEquals(
                emptyList(),
                page.deletedIds,
            )

            recovered.addAll(
                page.records.map { it.id.value }
            )

            cursor = page.nextCursor

            pages++

            check(pages <= 10) {
                "Recovery cursor did not terminate"
            }

        } while (cursor != "0-0")

        assertEquals(
            fixture.records.map { it.id.value }.toSet(),
            recovered.toSet(),
        )

        assertEquals(
            5,
            recovered.size,
        )

        assertTrue(pages >= 3)
    }

    // TEST 3: An active worker must not be marked FAILED
    // even when its attempt budget has been reached.

    @Test
    fun activeClaimIsProtectedFromRetryExhaustion() {

        val event = newEvent()

        val first = (
                processing.claim(
                    event,
                    60_000,
                    2,
                ) as ClaimResult.Acquired
                ).claim

        assertTrue(
            processing.release(
                first,
                IllegalStateException("Temporary failure"),
            )
        )

        val second = (
                processing.claim(
                    event,
                    60_000,
                    2,
                ) as ClaimResult.Acquired
                ).claim

        assertEquals(
            2,
            second.attempts,
        )

        val fixture = pendingStream(
            listOf(event.toFields())
        )

        markIdle(fixture)

        val consumer = consumer(fixture)

        consumer.recoverPending()

        assertEquals(
            "PROCESSING",
            stateOf(event.eventId),
        )

        assertEquals(
            2,
            attemptsOf(event.eventId),
        )

        assertEquals(
            1L,
            pendingCount(fixture),
        )

        assertEquals(
            0,
            deadLetters(fixture).size,
        )

        // The original worker can still finalize its claim.

        TransactionTemplate(
            transactionManager
        ).execute {

            processing.complete(
                second,
                TerminalProcessingState.SKIPPED,
                "SNIPPET_UNAVAILABLE",
            )
        }

        consumer.processRecord(
            fixture.records.single(),
            recovered = true,
        )

        assertEquals(
            0L,
            pendingCount(fixture),
        )

        assertEquals(
            0,
            deadLetters(fixture).size,
        )
    }

    // TEST 4: An expired final claim exhausts the budget.

    @Test
    fun expiredFinalClaimBecomesFailed() {

        val event = newEvent()

        val claim = (
                processing.claim(
                    event,
                    60_000,
                    1,
                ) as ClaimResult.Acquired
                ).claim

        jdbc.update(
            """
            UPDATE analysis_event_processing
            SET claim_expires_at =
                clock_timestamp() - interval '1 second'
            WHERE event_id = ?
            """.trimIndent(),
            event.eventId,
        )

        assertEquals(
            ClaimResult.Exhausted,
            processing.claim(
                event,
                60_000,
                1,
            ),
        )

        assertEquals(
            "FAILED",
            stateOf(event.eventId),
        )

        assertEquals(
            1,
            attemptsOf(event.eventId),
        )

        assertEquals(
            false,
            processing.renew(
                claim,
                60_000,
            ),
        )

        assertEquals(
            false,
            processing.release(
                claim,
                IllegalStateException("Expired worker"),
            ),
        )

        assertEquals(
            ClaimResult.Exhausted,
            processing.claim(
                event,
                60_000,
                1,
            ),
        )

        // FAILED does not turn contradictory payloads
        // into valid duplicate events.

        assertEquals(
            ClaimResult.InvalidPayload,
            processing.claim(
                event.copy(
                    sourceRevision = UUID.randomUUID()
                ),
                60_000,
                1,
            ),
        )
    }

    // TEST 5: Retry a temporarily unavailable snippet.
    // Once the configured attempt limit is exhausted,
    // transfer the message to the dead-letter stream.

    @Test
    fun retryableEventEventuallyMovesToDeadLetter() {

        val event = pendingOwnershipEvent()

        val fixture = pendingStream(
            listOf(event.toFields())
        )

        val consumer = consumer(fixture)

        // First actual processing attempt.

        consumer.processRecord(
            fixture.records.single()
        )

        assertEquals(
            "PENDING",
            stateOf(event.eventId),
        )

        assertEquals(
            1,
            attemptsOf(event.eventId),
        )

        assertEquals(
            1L,
            pendingCount(fixture),
        )

        // Second actual processing attempt.

        markIdle(fixture)

        consumer.recoverPending()

        assertEquals(
            2,
            attemptsOf(event.eventId),
        )

        assertEquals(
            "PENDING",
            stateOf(event.eventId),
        )

        assertEquals(
            1L,
            pendingCount(fixture),
        )

        // Third delivery exhausts the budget without
        // performing a third processing attempt.

        markIdle(fixture)

        consumer.recoverPending()

        assertEquals(
            "FAILED",
            stateOf(event.eventId),
        )

        assertEquals(
            2,
            attemptsOf(event.eventId),
        )

        assertEquals(
            0L,
            pendingCount(fixture),
        )

        val deadLetter = deadLetters(
            fixture
        ).single()

        assertEquals(
            "ATTEMPTS_EXHAUSTED",
            deadLetter.value["reason"],
        )

        assertEquals(
            event.eventId.toString(),
            deadLetter.value["payload:eventId"],
        )

        assertEquals(
            fixture.records.single().id.value,
            deadLetter.value["originalRecordId"],
        )

        assertEquals(
            ProcessingOutcome.FAILED,
            processor.process(event),
        )
    }

    // TEST 6: Malformed and invalid records are quarantined,
    // without blocking valid events in the same recovery page.

    @Test
    fun malformedAndInvalidRecordsDoNotBlockValidEvents() {

        val valid = newEvent()

        val invalid = newEvent().copy(
            configRevision = null,
        )

        val malformed = mapOf(
            "eventId" to "not-a-valid-uuid",
        )

        val fixture = pendingStream(
            listOf(
                malformed,
                invalid.toFields(),
                valid.toFields(),
            )
        )

        val consumer = consumer(fixture)

        markIdle(fixture)

        consumer.recoverPending()

        assertEquals(
            0L,
            pendingCount(fixture),
        )

        assertEquals(
            "SKIPPED",
            stateOf(valid.eventId),
        )

        val deadLetters = deadLetters(fixture)

        assertEquals(
            2,
            deadLetters.size,
        )

        assertEquals(
            setOf(
                "MALFORMED_EVENT",
                "INVALID_PAYLOAD",
            ),
            deadLetters.map {
                it.value["reason"]
            }.toSet(),
        )
    }

    // TEST 7: If dead-letter publication fails,
    // the original message must remain pending.

    @Test
    fun failedDeadLetterPublicationDoesNotAcknowledgeOriginal() {

        val event = newEvent()

        // Exhaust the processing budget.

        repeat(2) {

            val claim = (
                    processing.claim(
                        event,
                        60_000,
                        2,
                    ) as ClaimResult.Acquired
                    ).claim

            assertTrue(
                processing.release(
                    claim,
                    IllegalStateException("Temporary failure"),
                )
            )
        }

        val fixture = pendingStream(
            listOf(event.toFields())
        )

        // Simulate a dead-letter destination that cannot
        // accept XADD because the Redis key has the wrong type.

        redisTemplate.opsForValue().set(
            fixture.deadLetter,
            "not-a-stream",
        )

        val consumer = consumer(fixture)

        consumer.processRecord(
            fixture.records.single()
        )

        assertEquals(
            "FAILED",
            stateOf(event.eventId),
        )

        assertEquals(
            1L,
            pendingCount(fixture),
        )

        assertEquals(
            "not-a-stream",
            redisTemplate.opsForValue().get(
                fixture.deadLetter
            ),
        )

        // Restore the destination in the disposable Redis.

        redisTemplate.delete(
            fixture.deadLetter
        )

        markIdle(fixture)

        consumer.recoverPending()

        assertEquals(
            0L,
            pendingCount(fixture),
        )

        assertEquals(
            1,
            deadLetters(fixture).size,
        )

        // Repeating an already successful transfer must
        // not produce another dead-letter entry.

        val publisher = AnalysisDeadLetterPublisher(
            redisTemplate
        )

        assertEquals(
            false,
            publisher.publishAndAcknowledge(
                streamName = fixture.stream,
                groupName = fixture.group,
                deadLetterStream = fixture.deadLetter,
                recordId = fixture.records.single().id,
                reason = "ATTEMPTS_EXHAUSTED",
            ),
        )

        assertEquals(
            1,
            deadLetters(fixture).size,
        )
    }

    // TEST 8: Deleted stream entries are detected
    // and removed from the Redis pending-entry list.

    @Test
    fun recoveryReportsDeletedPendingEntries() {

        val event = newEvent()

        val fixture = pendingStream(
            listOf(event.toFields())
        )

        markIdle(fixture)

        val record = fixture.records.single()

        operations.delete(
            fixture.stream,
            record.id,
        )

        val recovery = AnalysisStreamRecovery(
            redisTemplate
        )

        val page = recovery.recover(
            streamName = fixture.stream,
            groupName = fixture.group,
            consumerName = "recovery-worker",
            minIdleMillis = 60_000,
            cursor = "0-0",
            batchSize = 10,
        )

        assertEquals(
            listOf(record.id.value),
            page.deletedIds,
        )

        assertEquals(
            emptyList(),
            page.records,
        )

        assertEquals(
            0L,
            pendingCount(fixture),
        )
    }

    // ======================================================
    // Helpers
    // ======================================================

    private fun newEvent(): AnalysisEvent {

        return AnalysisEvent(
            type = AnalysisEventType.FORMAT,
            snippetId = UUID.randomUUID(),
            userId = "owner",
            sourceRevision = UUID.randomUUID(),
            configRevision = UUID.randomUUID(),
        )
    }

    private fun pendingOwnershipEvent(): AnalysisEvent {

        val owner = "owner-${UUID.randomUUID()}"
        val source = "println(1);"

        val jwt = Jwt.withTokenValue("test")
            .header("alg", "test")
            .subject(owner)
            .claim("test/user", true)
            .build()

        Mockito.`when`(
            engine.validate(source, "1.0")
        ).thenReturn(
            ValidationResponse(
                true,
                emptyList(),
            )
        )

        Mockito.doNothing().`when`(assets).storeAsset(
            Mockito.anyString(),
            Mockito.anyString(),
        )

        val id = UUID.fromString(
            snippetService.createSnippet(
                SnippetCreateRequest(
                    "V10 recovery test",
                    null,
                    source,
                    "PrintScript",
                    "1.0",
                ),
                jwt,
            ).id
        )

        jdbc.update(
            """
            UPDATE snippet_ownership_lifecycle
            SET state = 'PENDING_REGISTRATION'
            WHERE snippet_id = ?
            """.trimIndent(),
            id,
        )

        val snippet = snippets.findByIdWithLanguage(
            id
        )!!

        return AnalysisEvent(
            type = AnalysisEventType.FORMAT,
            snippetId = id,
            userId = owner,
            sourceRevision = snippet.sourceRevision,
            configRevision = UUID.randomUUID(),
        )
    }

    private fun pendingStream(
        payloads: List<Map<String, String>>,
    ): StreamFixture {

        val suffix = UUID.randomUUID()

        val stream = "v10-test-$suffix"
        val group = "v10-group-$suffix"
        val deadLetter = "v10-dead-letter-$suffix"

        payloads.forEach { payload ->

            operations.add(
                stream,
                payload,
            )
        }

        operations.createGroup(
            stream,
            ReadOffset.from("0-0"),
            group,
        )

        val records = operations.read(
            Consumer.from(
                group,
                "abandoned-worker",
            ),
            StreamReadOptions.empty()
                .count(100),
            StreamOffset.create(
                stream,
                ReadOffset.lastConsumed(),
            ),
        ).orEmpty()

        assertEquals(
            payloads.size,
            records.size,
        )

        return StreamFixture(
            stream = stream,
            group = group,
            deadLetter = deadLetter,
            records = records,
        )
    }

    // Simulate abandoned pending messages without Thread.sleep.
    // XCLAIM sets their Redis idle time to 120 seconds.

    private fun markIdle(
        fixture: StreamFixture,
    ) {

        val script = DefaultRedisScript(
            """
            local claimed = redis.call(
                'XCLAIM',
                KEYS[1],
                ARGV[1],
                'abandoned-worker',
                0,
                ARGV[2],
                'IDLE',
                120000,
                'JUSTID'
            )

            return #claimed
            """.trimIndent(),
            Long::class.javaObjectType,
        )

        fixture.records.forEach { record ->

            assertEquals(
                1L,
                redisTemplate.execute(
                    script,
                    listOf(fixture.stream),
                    fixture.group,
                    record.id.value,
                ),
            )
        }
    }

    private fun consumer(
        fixture: StreamFixture,
    ): AnalysisEventConsumer {

        return AnalysisEventConsumer(
            redisTemplate,
            processor,
            fixture.stream,
            fixture.group,
            fixture.deadLetter,
            60_000,
            10,
        )
    }

    private fun pendingCount(
        fixture: StreamFixture,
    ): Long {

        return operations.pending(
            fixture.stream,
            fixture.group,
        )!!.totalPendingMessages
    }

    private fun deadLetters(
        fixture: StreamFixture,
    ): List<MapRecord<String, String, String>> {

        return operations.range(
            fixture.deadLetter,
            Range.unbounded<String>(),
        ).orEmpty()
    }

    private fun stateOf(
        eventId: UUID,
    ): String {

        return jdbc.queryForObject(
            """
            SELECT state
            FROM analysis_event_processing
            WHERE event_id = ?
            """.trimIndent(),
            String::class.java,
            eventId,
        )!!
    }

    private fun attemptsOf(
        eventId: UUID,
    ): Int {

        return jdbc.queryForObject(
            """
            SELECT attempts
            FROM analysis_event_processing
            WHERE event_id = ?
            """.trimIndent(),
            Int::class.java,
            eventId,
        )!!
    }

    companion object {

        @Container
        @JvmField
        val postgres = PostgreSQLContainer(
            "postgres:16.6-alpine",
        )

        @Container
        @JvmField
        val redis = GenericContainer<Nothing>(
            DockerImageName.parse("redis:7-alpine")
        ).apply {

            withExposedPorts(6379)
        }

        @DynamicPropertySource
        @JvmStatic
        fun infrastructure(
            registry: DynamicPropertyRegistry,
        ) {

            registry.add(
                "spring.datasource.url",
                postgres::getJdbcUrl,
            )

            registry.add(
                "spring.datasource.username",
                postgres::getUsername,
            )

            registry.add(
                "spring.datasource.password",
                postgres::getPassword,
            )

            registry.add(
                "spring.data.redis.host",
                redis::getHost,
            )

            registry.add(
                "spring.data.redis.port"
            ) {
                redis.getMappedPort(6379)
            }
        }
    }
}