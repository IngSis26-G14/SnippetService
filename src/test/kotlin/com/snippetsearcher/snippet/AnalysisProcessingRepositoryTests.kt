package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisProcessingRepository
import com.snippetsearcher.snippet.messaging.ClaimResult
import com.snippetsearcher.snippet.messaging.EffectiveRevisions
import com.snippetsearcher.snippet.messaging.LostProcessingClaim
import com.snippetsearcher.snippet.messaging.TerminalProcessingState
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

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
class AnalysisProcessingRepositoryTests {

    @Autowired
    lateinit var processing: AnalysisProcessingRepository

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    // Test 1: Duplicate delivery and terminal completion.

    @Test
    fun processingClaimPreventsDuplicateCompletion() {

        val event = newEvent()

        val first = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        assertEquals(
            ClaimResult.Busy,
            processing.claim(event, 30_000),
        )

        processing.pinRevisions(
            first.claim,
            revisionsFor(event),
        )

        TransactionTemplate(transactionManager).execute {

            processing.complete(
                first.claim,
                TerminalProcessingState.COMPLETED,
            )
        }

        assertEquals(
            "COMPLETED",
            stateOf(event.eventId),
        )

        assertEquals(
            ClaimResult.Terminal,
            processing.claim(event, 30_000),
        )

        val contradictory = event.copy(
            sourceRevision = UUID.randomUUID(),
        )

        assertEquals(
            ClaimResult.InvalidPayload,
            processing.claim(contradictory, 30_000),
        )
    }

    // Test 2: Expired claims cannot persist or complete work.

    @Test
    fun expiredProcessingClaimCannotCommit() {

        val event = newEvent()

        val first = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        expireClaim(event.eventId)

        assertEquals(
            false,
            processing.renew(first.claim, 30_000),
        )

        val second = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        assertNotEquals(
            first.claim.claimToken,
            second.claim.claimToken,
        )

        assertFailsWith<LostProcessingClaim> {

            TransactionTemplate(transactionManager).execute {

                processing.requireValidClaim(
                    first.claim,
                )
            }
        }

        assertFailsWith<LostProcessingClaim> {

            TransactionTemplate(transactionManager).execute {

                processing.complete(
                    first.claim,
                    TerminalProcessingState.SKIPPED,
                )
            }
        }

        assertEquals(
            false,
            processing.release(
                first.claim,
                IllegalStateException("Obsolete worker"),
            ),
        )

        assertEquals(
            true,
            processing.renew(
                second.claim,
                30_000,
            ),
        )

        assertEquals(
            "PROCESSING",
            stateOf(event.eventId),
        )
    }

    // Test 3: Legacy event revisions remain immutable across retries.

    @Test
    fun processingRetriesPreservePinnedRevisions() {

        val event = newEvent().copy(
            sourceRevision = null,
            configRevision = null,
        )

        val first = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        val original = EffectiveRevisions(
            ownerId = "owner",
            sourceRevision = UUID.randomUUID(),
            configRevision = UUID.randomUUID(),
        )

        assertEquals(
            original,
            processing.pinRevisions(
                first.claim,
                original,
            ),
        )

        assertEquals(
            true,
            processing.release(
                first.claim,
                IllegalStateException("Temporary failure"),
            ),
        )

        assertEquals(
            "PENDING",
            stateOf(event.eventId),
        )

        val second = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        val newer = EffectiveRevisions(
            ownerId = "owner",
            sourceRevision = UUID.randomUUID(),
            configRevision = UUID.randomUUID(),
        )

        assertEquals(
            original,
            processing.pinRevisions(
                second.claim,
                newer,
            ),
        )

        assertEquals(
            2,
            second.claim.attempts,
        )
    }

    // Test 4: Completion participates in the enclosing transaction.

    @Test
    fun processingCompletionRollsBackWithTransaction() {

        val event = newEvent()

        val acquired = processing.claim(
            event,
            30_000,
        ) as ClaimResult.Acquired

        processing.pinRevisions(
            acquired.claim,
            revisionsFor(event),
        )

        assertFailsWith<IllegalStateException> {

            TransactionTemplate(transactionManager).execute {

                processing.complete(
                    acquired.claim,
                    TerminalProcessingState.COMPLETED,
                )

                error("Force transaction rollback")
            }
        }

        assertEquals(
            "PROCESSING",
            stateOf(event.eventId),
        )

        TransactionTemplate(transactionManager).execute {

            processing.complete(
                acquired.claim,
                TerminalProcessingState.COMPLETED,
            )
        }

        assertEquals(
            ClaimResult.Terminal,
            processing.claim(event, 30_000),
        )
    }

    // Test 5: Concurrent consumers cannot acquire the same event.

    @Test
    fun concurrentConsumersCannotAcquireSameEvent() {

        val event = newEvent()

        val barrier = CyclicBarrier(2)

        val results = Executors
            .newFixedThreadPool(2)
            .use { executor ->

                (0..1).map {

                    executor.submit<ClaimResult> {

                        barrier.await(
                            5,
                            TimeUnit.SECONDS,
                        )

                        processing.claim(
                            event,
                            30_000,
                        )
                    }

                }.map { future ->

                    future.get(
                        10,
                        TimeUnit.SECONDS,
                    )
                }
            }

        assertEquals(
            1,
            results.filterIsInstance<
                    ClaimResult.Acquired
                    >().size,
        )

        assertEquals(
            1,
            results.count {
                it == ClaimResult.Busy
            },
        )

        assertEquals(
            "PROCESSING",
            stateOf(event.eventId),
        )
    }

    // Helpers.

    private fun newEvent(
        type: AnalysisEventType = AnalysisEventType.FORMAT,
    ): AnalysisEvent {

        return AnalysisEvent(
            type = type,
            snippetId = UUID.randomUUID(),
            userId = "owner",
            sourceRevision = UUID.randomUUID(),
            configRevision =
                if (type == AnalysisEventType.TEST_EXECUTION) {
                    null
                } else {
                    UUID.randomUUID()
                },
        )
    }

    private fun revisionsFor(
        event: AnalysisEvent,
    ): EffectiveRevisions {

        return EffectiveRevisions(
            ownerId = "owner",
            sourceRevision = requireNotNull(
                event.sourceRevision,
            ),
            configRevision = event.configRevision,
        )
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

    private fun expireClaim(
        eventId: UUID,
    ) {

        jdbc.update(
            """
            UPDATE analysis_event_processing
            SET claim_expires_at =
                clock_timestamp() - interval '1 second'
            WHERE event_id = ?
            """.trimIndent(),
            eventId,
        )
    }

    // Disposable PostgreSQL infrastructure.

    companion object {

        @Container
        @JvmField
        val postgres = PostgreSQLContainer(
            "postgres:16.6-alpine",
        )

        @DynamicPropertySource
        @JvmStatic
        fun database(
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
        }
    }
}