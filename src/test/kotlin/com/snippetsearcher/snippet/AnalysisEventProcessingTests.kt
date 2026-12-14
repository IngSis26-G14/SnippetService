package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisEventConsumer
import com.snippetsearcher.snippet.messaging.AnalysisEventProcessor
import com.snippetsearcher.snippet.messaging.AnalysisEventPublisher
import com.snippetsearcher.snippet.messaging.AnalysisProcessingRepository
import com.snippetsearcher.snippet.messaging.ClaimResult
import com.snippetsearcher.snippet.messaging.EffectiveRevisions
import com.snippetsearcher.snippet.messaging.LostProcessingClaim
import com.snippetsearcher.snippet.messaging.ProcessingOutcome
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.service.AnalysisProcessor
import com.snippetsearcher.snippet.service.BackgroundAnalysisPersistenceService
import com.snippetsearcher.snippet.service.SnippetPersistenceService
import com.snippetsearcher.snippet.service.SnippetService
import com.snippetsearcher.snippet.service.TestPersistenceService
import com.snippetsearcher.snippet.service.TestService
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.connection.stream.Consumer
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.connection.stream.StreamOffset
import org.springframework.data.redis.connection.stream.StreamReadOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.node.JsonNodeFactory
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Testcontainers
@SpringBootTest(
    properties = [
        "spring.config.import=",
        "app.redis.consumer.enabled=false",
        "app.ownership.reconciliation.enabled=false",
        "app.outbox.enabled=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.invalid/",
        "spring.security.oauth2.resourceserver.jwt.audiences=test",
        "auth0.claims-namespace=test",
        "services.asset.base-url=http://localhost.invalid",
        "services.auth.base-url=http://localhost.invalid",
        "services.printscript.base-url=http://localhost.invalid",
        "services.api-key=test-only",
    ]
)
class AnalysisEventProcessingTests {

    @Autowired
    lateinit var processor: AnalysisEventProcessor

    @Autowired
    lateinit var processing: AnalysisProcessingRepository

    @Autowired
    lateinit var analysisProcessor: AnalysisProcessor

    @Autowired
    lateinit var persistence: BackgroundAnalysisPersistenceService

    @Autowired
    lateinit var snippets: SnippetRepository

    @Autowired
    lateinit var snippetService: SnippetService

    @Autowired
    lateinit var snippetPersistence: SnippetPersistenceService

    @Autowired
    lateinit var testPersistence: TestPersistenceService

    @Autowired
    lateinit var testService: TestService

    @Autowired
    lateinit var configs: AnalysisConfigService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var redisTemplate: StringRedisTemplate

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @MockitoBean
    lateinit var auth: AuthServiceClient

    @MockitoBean
    lateinit var engine: PrintScriptServiceClient

    @MockitoSpyBean
    lateinit var assets: AssetServiceClient

    private val source = "println(1);"

    private data class Fixture(
        val id: UUID,
        val owner: String,
        val jwt: Jwt,
        val revision: UUID,
    )

    // TEST 1: Duplicate formatting events persist one result.
    // The event userId cannot select another owner's configuration.

    @Test
    fun duplicateFormattingEventCommitsOnlyOneResult() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        stubFormatting()

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            ProcessingOutcome.ALREADY_TERMINAL,
            processor.process(event),
        )

        assertEquals(
            1,
            logCount(fixture.id, "format"),
        )

        assertEquals(
            "COMPLETED",
            processingState(event.eventId),
        )

        assertEquals(
            fixture.owner,
            jdbc.queryForObject(
                """
                SELECT config_owner_id
                FROM log
                WHERE snippet_id = ?
                """.trimIndent(),
                String::class.java,
                fixture.id,
            ),
        )

        Mockito.verify(
            engine,
            Mockito.times(1),
        ).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // TEST 2: Duplicate linting events persist one result.

    @Test
    fun duplicateLintingEventCommitsOnlyOneResult() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.LINT,
        )

        Mockito.`when`(
            engine.lint(
                source,
                "1.0",
                emptyMap(),
            )
        ).thenReturn(
            LintResponse(
                true,
                true,
                emptyList(),
                emptyList(),
            )
        )

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            ProcessingOutcome.ALREADY_TERMINAL,
            processor.process(event),
        )

        assertEquals(
            1,
            logCount(fixture.id, "lint"),
        )

        Mockito.verify(
            engine,
            Mockito.times(1),
        ).lint(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // TEST 3: Concurrent deliveries cannot both commit results.

    @Test
    fun concurrentDuplicateDeliveryDoesNotRepeatComputation() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        val started = CountDownLatch(1)
        val continueExecution = CountDownLatch(1)

        Mockito.doAnswer {

            started.countDown()

            check(
                continueExecution.await(
                    10,
                    TimeUnit.SECONDS,
                )
            )

            FormatResponse(
                true,
                "formatted",
                emptyList(),
            )

        }.`when`(engine).format(
            source,
            "1.0",
            emptyMap(),
        )

        Executors.newSingleThreadExecutor().use { executor ->

            val first = executor.submit<ProcessingOutcome> {

                processor.process(event)
            }

            try {

                assertTrue(
                    started.await(
                        5,
                        TimeUnit.SECONDS,
                    )
                )

                assertEquals(
                    ProcessingOutcome.BUSY,
                    processor.process(event),
                )

            } finally {

                continueExecution.countDown()
            }

            assertEquals(
                ProcessingOutcome.COMPLETED,
                first.get(
                    10,
                    TimeUnit.SECONDS,
                ),
            )
        }

        assertEquals(
            1,
            logCount(fixture.id, "format"),
        )

        Mockito.verify(
            engine,
            Mockito.times(1),
        ).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // TEST 4: Obsolete events skip remote computation.

    @Test
    fun obsoleteSourceAndConfigurationAreSkipped() {

        val fixture = createSnippet()

        val valid = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        val oldSource = valid.copy(
            eventId = UUID.randomUUID(),
            sourceRevision = UUID.randomUUID(),
        )

        val oldConfiguration = valid.copy(
            eventId = UUID.randomUUID(),
            configRevision = UUID.randomUUID(),
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(oldSource),
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(oldConfiguration),
        )

        assertEquals(
            "SKIPPED",
            processingState(oldSource.eventId),
        )

        assertEquals(
            "SKIPPED",
            processingState(oldConfiguration.eventId),
        )

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        Mockito.verify(
            engine,
            Mockito.never(),
        ).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // TEST 5: Source changes during computation reject stale results.

    @Test
    fun sourceChangeDuringFormattingPreventsPersistence() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        Mockito.doAnswer {

            replaceSource(fixture)

            FormatResponse(
                true,
                "obsolete formatted result",
                emptyList(),
            )

        }.`when`(engine).format(
            source,
            "1.0",
            emptyMap(),
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(event),
        )

        assertEquals(
            "SKIPPED",
            processingState(event.eventId),
        )

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        assertNotEquals(
            fixture.revision,
            snippets.findByIdWithLanguage(
                fixture.id
            )!!.sourceRevision,
        )
    }

    // TEST 6: Configuration changes during computation reject stale results.

    @Test
    fun configurationChangeDuringFormattingPreventsPersistence() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        Mockito.doAnswer {

            configs.updateFormatConfig(
                fixture.owner,
                AnalysisConfigRequest(
                    mapOf(
                        "enforce-spacing-around-equals" to
                                JsonNodeFactory.instance.booleanNode(true)
                    )
                ),
            )

            FormatResponse(
                true,
                "obsolete formatted result",
                emptyList(),
            )

        }.`when`(engine).format(
            source,
            "1.0",
            emptyMap(),
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(event),
        )

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        assertNotEquals(
            event.configRevision,
            configs.getFormatSnapshot(
                fixture.owner
            ).revision,
        )
    }

    // TEST 7: Legacy events preserve revisions across failed attempts.

    @Test
    fun legacyEventDoesNotMoveToNewerSourceAfterFailure() {

        val fixture = createSnippet()

        val event = AnalysisEvent(
            type = AnalysisEventType.FORMAT,
            snippetId = fixture.id,
            userId = "untrusted-user",
        )

        Mockito.doThrow(
            IllegalStateException("Temporary service failure")
        ).`when`(engine).format(
            source,
            "1.0",
            emptyMap(),
        )

        assertEquals(
            ProcessingOutcome.RETRYABLE,
            processor.process(event),
        )

        assertEquals(
            "PENDING",
            processingState(event.eventId),
        )

        assertEquals(
            fixture.revision,
            jdbc.queryForObject(
                """
                SELECT effective_source_revision
                FROM analysis_event_processing
                WHERE event_id = ?
                """.trimIndent(),
                UUID::class.java,
                event.eventId,
            ),
        )

        replaceSource(fixture)

        stubFormatting()

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(event),
        )

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        Mockito.verify(
            engine,
            Mockito.times(1),
        ).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // TEST 8: Pending ownership is retryable.
    // Deleted snippets produce a durable skipped outcome.

    @Test
    fun pendingOwnershipAndDeletedSnippetHaveDifferentOutcomes() {

        val pending = createSnippet()

        jdbc.update(
            """
            UPDATE snippet_ownership_lifecycle
            SET state = 'PENDING_REGISTRATION'
            WHERE snippet_id = ?
            """.trimIndent(),
            pending.id,
        )

        val pendingEvent = eventFor(
            pending,
            AnalysisEventType.FORMAT,
        )

        assertEquals(
            ProcessingOutcome.RETRYABLE,
            processor.process(pendingEvent),
        )

        assertEquals(
            "PENDING",
            processingState(pendingEvent.eventId),
        )

        val deleted = createSnippet()

        val deletedEvent = eventFor(
            deleted,
            AnalysisEventType.FORMAT,
        )

        snippetService.deleteSnippet(
            deleted.id,
            deleted.jwt,
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(deletedEvent),
        )

        assertEquals(
            "SKIPPED",
            processingState(deletedEvent.eventId),
        )

        assertEquals(
            ProcessingOutcome.ALREADY_TERMINAL,
            processor.process(deletedEvent),
        )
    }

    // TEST 9: Result persistence and completion roll back together.

    @Test
    fun resultAndCompletionRollBackTogether() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        val claim = (
                processing.claim(event, 60_000)
                        as ClaimResult.Acquired
                ).claim

        val config = configs.getFormatSnapshot(
            fixture.owner,
        )

        processing.pinRevisions(
            claim,
            EffectiveRevisions(
                fixture.owner,
                fixture.revision,
                config.revision,
            ),
        )

        stubFormatting()

        val computed = analysisProcessor.computeFormatting(
            snippets.findByIdWithLanguage(fixture.id)!!,
            config,
        )

        assertFailsWith<IllegalStateException> {

            TransactionTemplate(
                transactionManager
            ).execute {

                persistence.completeFormatting(
                    claim,
                    computed,
                )

                error("Force transaction rollback")
            }
        }

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        assertEquals(
            "PROCESSING",
            processingState(event.eventId),
        )

        assertEquals(
            true,
            processing.release(
                claim,
                IllegalStateException("Retry"),
            ),
        )

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            1,
            logCount(fixture.id, "format"),
        )
    }

    // TEST 10: A stale worker cannot persist an analysis result.

    @Test
    fun expiredWorkerCannotPersistFormatting() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        val oldClaim = (
                processing.claim(event, 60_000)
                        as ClaimResult.Acquired
                ).claim

        val config = configs.getFormatSnapshot(
            fixture.owner,
        )

        processing.pinRevisions(
            oldClaim,
            EffectiveRevisions(
                fixture.owner,
                fixture.revision,
                config.revision,
            ),
        )

        stubFormatting()

        val computed = analysisProcessor.computeFormatting(
            snippets.findByIdWithLanguage(fixture.id)!!,
            config,
        )

        jdbc.update(
            """
            UPDATE analysis_event_processing
            SET claim_expires_at =
                clock_timestamp() - interval '1 second'
            WHERE event_id = ?
            """.trimIndent(),
            event.eventId,
        )

        val newClaim = (
                processing.claim(event, 60_000)
                        as ClaimResult.Acquired
                ).claim

        assertNotEquals(
            oldClaim.claimToken,
            newClaim.claimToken,
        )

        assertFailsWith<LostProcessingClaim> {

            persistence.completeFormatting(
                oldClaim,
                computed,
            )
        }

        assertEquals(
            0,
            logCount(fixture.id, "format"),
        )

        persistence.completeFormatting(
            newClaim,
            computed,
        )

        assertEquals(
            1,
            logCount(fixture.id, "format"),
        )
    }

    // TEST 11: A failed batch does not persist partial results.
    // Retrying the event commits the entire batch once.

    @Test
    fun failedBackgroundBatchLeavesNoPartialResults() {

        val fixture = createSnippet()

        val first = testPersistence.createTest(
            fixture.id,
            TestCreateRequest(
                "First test",
                listOf("1"),
                listOf("1"),
            ),
        )

        val second = testPersistence.createTest(
            fixture.id,
            TestCreateRequest(
                "Second test",
                listOf("2"),
                listOf("2"),
            ),
        )

        val ordered = listOf(first, second)
            .sortedBy { it.id }

        Mockito.`when`(
            engine.execute(
                source,
                "1.0",
                ordered.first().input,
            )
        ).thenReturn(
            ExecutionResponse(
                true,
                ordered.first().output,
                emptyList(),
            )
        )

        Mockito.doThrow(
            IllegalStateException("Engine unavailable")
        ).`when`(engine).execute(
            source,
            "1.0",
            ordered.last().input,
        )

        val event = eventFor(
            fixture,
            AnalysisEventType.TEST_EXECUTION,
        )

        assertEquals(
            ProcessingOutcome.RETRYABLE,
            processor.process(event),
        )

        assertEquals(
            0,
            logCount(fixture.id, "test_execution"),
        )

        Mockito.doReturn(
            ExecutionResponse(
                true,
                listOf("different output"),
                emptyList(),
            )
        ).`when`(engine).execute(
            source,
            "1.0",
            ordered.last().input,
        )

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            2,
            logCount(fixture.id, "test_execution"),
        )

        assertEquals(
            ProcessingOutcome.ALREADY_TERMINAL,
            processor.process(event),
        )

        assertEquals(
            2,
            logCount(fixture.id, "test_execution"),
        )
    }

    // TEST 12: Test definitions changing during a batch
    // must prevent stale results from committing.

    @Test
    fun changedTestDefinitionRejectsBackgroundBatch() {

        val fixture = createSnippet()

        val test = testPersistence.createTest(
            fixture.id,
            TestCreateRequest(
                "Original test",
                listOf("1"),
                listOf("1"),
            ),
        )

        val event = eventFor(
            fixture,
            AnalysisEventType.TEST_EXECUTION,
        )

        Mockito.doAnswer {

            testPersistence.updateTest(
                fixture.id,
                test.id,
                TestCreateRequest(
                    "Changed test",
                    listOf("2"),
                    listOf("2"),
                ),
            )

            ExecutionResponse(
                true,
                listOf("1"),
                emptyList(),
            )

        }.`when`(engine).execute(
            source,
            "1.0",
            listOf("1"),
        )

        assertEquals(
            ProcessingOutcome.RETRYABLE,
            processor.process(event),
        )

        assertEquals(
            0,
            logCount(fixture.id, "test_execution"),
        )

        Mockito.`when`(
            engine.execute(
                source,
                "1.0",
                listOf("2"),
            )
        ).thenReturn(
            ExecutionResponse(
                true,
                listOf("2"),
                emptyList(),
            )
        )

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            1,
            logCount(fixture.id, "test_execution"),
        )
    }

    // TEST 13: A source revision change invalidates a test batch.

    @Test
    fun sourceChangeDuringBackgroundTestsSkipsEvent() {

        val fixture = createSnippet()

        testPersistence.createTest(
            fixture.id,
            TestCreateRequest(
                "Test",
                listOf("1"),
                listOf("1"),
            ),
        )

        val event = eventFor(
            fixture,
            AnalysisEventType.TEST_EXECUTION,
        )

        Mockito.doAnswer {

            replaceSource(fixture)

            ExecutionResponse(
                true,
                listOf("1"),
                emptyList(),
            )

        }.`when`(engine).execute(
            source,
            "1.0",
            listOf("1"),
        )

        assertEquals(
            ProcessingOutcome.SKIPPED,
            processor.process(event),
        )

        assertEquals(
            0,
            logCount(fixture.id, "test_execution"),
        )
    }

    // TEST 14: An empty background test batch completes durably.

    @Test
    fun emptyTestBatchStillCompletes() {

        val fixture = createSnippet()

        val event = eventFor(
            fixture,
            AnalysisEventType.TEST_EXECUTION,
        )

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(event),
        )

        assertEquals(
            "COMPLETED",
            processingState(event.eventId),
        )

        assertEquals(
            0,
            logCount(fixture.id, "test_execution"),
        )

        assertEquals(
            ProcessingOutcome.ALREADY_TERMINAL,
            processor.process(event),
        )
    }

    // TEST 15: Manual test execution rejects obsolete source results.

    @Test
    fun manualTestCannotPersistResultForChangedSource() {

        val fixture = createSnippet()

        val test = testPersistence.createTest(
            fixture.id,
            TestCreateRequest(
                "Manual test",
                listOf("1"),
                listOf("1"),
            ),
        )

        Mockito.doAnswer {

            replaceSource(fixture)

            ExecutionResponse(
                true,
                listOf("1"),
                emptyList(),
            )

        }.`when`(engine).execute(
            source,
            "1.0",
            listOf("1"),
        )

        val failure = assertFailsWith<ResponseStatusException> {

            testService.executeTest(
                fixture.id,
                test.id,
                fixture.jwt,
            )
        }

        assertEquals(
            HttpStatus.CONFLICT,
            failure.statusCode,
        )

        assertEquals(
            0,
            logCount(fixture.id, "test_execution"),
        )
    }

    // TEST 16: Real Redis acknowledgment behavior.
    //
    // Simulate a worker committing PostgreSQL results but stopping
    // before ACK. Redelivery must not duplicate those results.
    // Nonterminal messages must remain pending.

    @Test
    fun redisAcknowledgesOnlyDurableTerminalOutcomes() {

        val fixture = createSnippet()

        val completed = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        )

        val busy = eventFor(
            fixture,
            AnalysisEventType.LINT,
        )

        val invalid = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        ).copy(
            configRevision = null,
        )

        val obsolete = eventFor(
            fixture,
            AnalysisEventType.FORMAT,
        ).copy(
            sourceRevision = UUID.randomUUID(),
        )

        val stream = "v9-test-${UUID.randomUUID()}"
        val group = "v9-group-${UUID.randomUUID()}"

        val publisher = AnalysisEventPublisher(
            redisTemplate,
            stream,
        )

        listOf(
            completed,
            busy,
            invalid,
            obsolete,
        ).forEach {

            publisher.publish(it)
        }

        val operations =
            redisTemplate.opsForStream<String, String>()

        operations.createGroup(
            stream,
            ReadOffset.from("0-0"),
            group,
        )

        val records = operations.read(
            Consumer.from(group, "test-worker"),
            StreamReadOptions.empty().count(10),
            StreamOffset.create(
                stream,
                ReadOffset.lastConsumed(),
            ),
        )!!

        assertEquals(
            4,
            records.size,
        )

        assertEquals(
            4L,
            operations.pending(
                stream,
                group,
            )!!.totalPendingMessages,
        )

        val byEvent = records.associateBy {

            AnalysisEvent.fromFields(
                it.value
            ).eventId
        }

        stubFormatting()

        // Commit the database result without acknowledging Redis.

        assertEquals(
            ProcessingOutcome.COMPLETED,
            processor.process(completed),
        )

        assertEquals(
            4L,
            operations.pending(
                stream,
                group,
            )!!.totalPendingMessages,
        )

        // Create a competing active processing claim.

        assertTrue(
            processing.claim(
                busy,
                60_000,
            ) is ClaimResult.Acquired
        )

        val consumer = AnalysisEventConsumer(
            redisTemplate,
            processor,
            stream,
            group,
        )

        // Simulate redelivery of the already completed record.

        consumer.processRecord(
            byEvent.getValue(completed.eventId),
        )

        // This obsolete event must be durably skipped and ACKed.

        consumer.processRecord(
            byEvent.getValue(obsolete.eventId),
        )

        // These messages must remain pending.

        consumer.processRecord(
            byEvent.getValue(busy.eventId),
        )

        consumer.processRecord(
            byEvent.getValue(invalid.eventId),
        )

        assertEquals(
            2L,
            operations.pending(
                stream,
                group,
            )!!.totalPendingMessages,
        )

        assertEquals(
            1,
            logCount(fixture.id, "format"),
        )

        Mockito.verify(
            engine,
            Mockito.times(1),
        ).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    // ==========================================================
    // Helpers
    // ==========================================================

    private fun createSnippet(): Fixture {

        val owner = "owner-${UUID.randomUUID()}"

        val jwt = Jwt.withTokenValue("test")
            .header("alg", "test")
            .subject(owner)
            .claim("test/user", true)
            .build()

        Mockito.`when`(
            engine.validate(
                source,
                "1.0",
            )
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
                    "V9 integration test",
                    null,
                    source,
                    "PrintScript",
                    "1.0",
                ),
                jwt,
            ).id,
        )

        val snippet = snippets.findByIdWithLanguage(
            id
        )!!

        Mockito.doReturn(
            source
        ).`when`(assets).getAsset(
            snippet.assetKey,
        )

        Mockito.`when`(
            auth.getPermission(
                id,
                jwt,
            )
        ).thenReturn(
            PermissionCheckResponse(
                id,
                owner,
                "OWNER",
                true,
                true,
                true,
            )
        )

        return Fixture(
            id,
            owner,
            jwt,
            snippet.sourceRevision,
        )
    }

    private fun eventFor(
        fixture: Fixture,
        type: AnalysisEventType,
    ): AnalysisEvent {

        val configRevision = when (type) {

            AnalysisEventType.FORMAT ->
                configs.getFormatSnapshot(
                    fixture.owner
                ).revision

            AnalysisEventType.LINT ->
                configs.getLintSnapshot(
                    fixture.owner
                ).revision

            AnalysisEventType.TEST_EXECUTION ->
                null
        }

        return AnalysisEvent(
            type = type,
            snippetId = fixture.id,
            userId = "untrusted-event-user",
            sourceRevision = fixture.revision,
            configRevision = configRevision,
        )
    }

    private fun stubFormatting() {

        Mockito.doReturn(
            FormatResponse(
                true,
                "formatted",
                emptyList(),
            )
        ).`when`(engine).format(
            source,
            "1.0",
            emptyMap(),
        )
    }

    private fun replaceSource(
        fixture: Fixture,
    ) {

        val revision = UUID.randomUUID()

        snippetPersistence.replaceSource(
            snippetId = fixture.id,
            expectedRevision = fixture.revision,
            newRevision = revision,
            codeUrl = "/v1/asset/snippets/revision-$revision.ps",
        )
    }

    private fun processingState(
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

    private fun logCount(
        snippetId: UUID,
        tag: String,
    ): Int {

        return jdbc.queryForObject(
            """
            SELECT count(*)
            FROM log l
            JOIN tag t ON t.id = l.tag_id
            WHERE l.snippet_id = ?
              AND t.name = ?
            """.trimIndent(),
            Int::class.java,
            snippetId,
            tag,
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