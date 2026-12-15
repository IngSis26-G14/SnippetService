package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.dto.validation.ValidationError
import com.snippetsearcher.snippet.exception.SnippetValidationException
import com.snippetsearcher.snippet.service.SnippetMetadataUpdate
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisEventConsumer
import com.snippetsearcher.snippet.messaging.AnalysisEventProcessor
import com.snippetsearcher.snippet.messaging.AnalysisEventPublisher
import com.snippetsearcher.snippet.messaging.AnalysisOutboxRelay
import com.snippetsearcher.snippet.messaging.AnalysisOutboxRepository
import com.snippetsearcher.snippet.models.Snippet
import com.snippetsearcher.snippet.repository.LanguageRepository
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.service.LogService
import com.snippetsearcher.snippet.service.EngineRevalidationPersistence
import com.snippetsearcher.snippet.service.OwnershipLifecycle
import com.snippetsearcher.snippet.service.SnippetPersistenceService
import com.snippetsearcher.snippet.service.SnippetService
import com.snippetsearcher.snippet.service.TestPersistenceService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.redis.connection.stream.ReadOffset
import org.springframework.data.redis.core.StringRedisTemplate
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
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Testcontainers
@SpringBootTest(properties = [
    "spring.config.import=",
    "app.redis.consumer.enabled=false",
    "app.ownership.reconciliation.enabled=false",
    "app.outbox.enabled=false",
    "app.analysis.producers.enabled=true",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.invalid/",
    "spring.security.oauth2.resourceserver.jwt.audiences=test",
    "auth0.claims-namespace=test",
    "services.asset.base-url=http://localhost.invalid",
    "services.auth.base-url=http://localhost.invalid",
    "services.printscript.base-url=http://localhost.invalid",
    "services.api-key=test-only",
])
class AutomaticAnalysisEventProducerTests {
    @Autowired lateinit var revalidation: EngineRevalidationPersistence
    @Autowired lateinit var lifecycle: OwnershipLifecycle
    @Autowired lateinit var configs: AnalysisConfigService
    @Autowired lateinit var snippets: SnippetRepository
    @Autowired lateinit var languages: LanguageRepository
    @Autowired lateinit var persistence: SnippetPersistenceService
    @Autowired lateinit var snippetService: SnippetService
    @Autowired lateinit var testPersistence: TestPersistenceService
    @Autowired lateinit var outbox: AnalysisOutboxRepository
    @Autowired lateinit var processor: AnalysisEventProcessor
    @Autowired lateinit var logs: LogService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var redisTemplate: StringRedisTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @MockitoBean lateinit var auth: AuthServiceClient
    @MockitoBean lateinit var engine: PrintScriptServiceClient
    @MockitoSpyBean lateinit var assets: AssetServiceClient

    private data class Fixture(val id: UUID, val owner: String, val revision: UUID)
    private data class QueuedEvent(
        val id: UUID,
        val type: AnalysisEventType,
        val owner: String,
        val sourceRevision: UUID,
        val configRevision: UUID?,
        val state: String,
    )

    // The database belongs exclusively to this Testcontainers test class.
    // Keep unrelated outbox entries from affecting the relay integration test.
    @AfterEach
    fun clearOutbox() {
        jdbc.update("DELETE FROM analysis_outbox")
    }

    @Test
    fun revalidationKeepsTerminalResultAcrossRetriesAndIgnoresSupersededSources() {
        val fixture = seedActive()
        markCompliance(fixture, valid = true)
        fun candidate(version: String) =
            revalidation.eligible(version, 1000).single { it.snippetId == fixture.id }

        val old = candidate("1.1.4")
        val valid = ValidationResponse(true, emptyList())
        assertTrue(revalidation.complete(old, valid))
        val current = candidate("1.1.5")
        val invalid = ValidationResponse(false, listOf(ValidationError("Syntax changed", 1, 1, "syntax")))
        revalidation.retry(current, IllegalStateException())
        assertEquals("1.1.4", revalidation.lastCompleted(fixture.id, fixture.revision)?.engineVersion)
        assertTrue(revalidation.complete(current, invalid))
        assertEquals(false, revalidation.lastCompleted(fixture.id, fixture.revision)?.valid)
        assertEquals(false, revalidation.complete(current, valid))
        revalidation.retry(current, IllegalStateException())

        val stale = candidate("1.1.6")
        val states = {
            jdbc.query(
                "SELECT engine_version, state, attempts FROM engine_revalidation WHERE snippet_id=? ORDER BY engine_version",
                { row, _ -> Triple(row.getString(1), row.getString(2), row.getInt(3)) }, fixture.id,
            )
        }
        val expected = listOf(Triple("1.1.4", "VALID", 1), Triple("1.1.5", "INVALID", 2))
        assertEquals(expected, states())
        assertEquals("valid", logs.getLatestLintStatus(fixture.id, fixture.owner, fixture.revision).status)
        val replacement = replaceSource(fixture)
        assertEquals(false, revalidation.complete(stale, valid))
        revalidation.retry(stale, IllegalStateException())
        assertEquals(expected, states())
        assertEquals(replacement, candidate("1.1.5").sourceRevision)
        assertEquals(null, revalidation.lastCompleted(fixture.id, replacement))
    }

    @Test
    fun activationEnqueuesExactlyTwoEventsAndRepeatedActivationDoesNotDuplicateThem() {
        val fixture = seedPending()
        assertEquals(emptyList(), events(fixture.id))
        assertTrue(lifecycle.activate(fixture.id, fixture.owner))
        val queued = events(fixture.id)
        assertEquals(2, queued.size)
        assertLatestAnalysisEvents(fixture.id, fixture.owner, fixture.revision)
        assertTrue(queued.all { it.state == "PENDING" })
        assertEquals(false, lifecycle.activate(fixture.id, fixture.owner))
        assertEquals(queued.toSet(), events(fixture.id).toSet())
    }

    @Test
    fun legacyOwnershipResolutionEnqueuesOnlyOnce() {
        val fixture = seedPending()
        // Model a pre-V7 snippet in the disposable database.
        jdbc.update("UPDATE snippet_ownership_lifecycle SET state='UNRESOLVED', owner_id=NULL WHERE snippet_id=?", fixture.id)
        assertTrue(lifecycle.resolve(fixture.id, fixture.owner))
        assertEquals("ACTIVE", lifecycle.get(fixture.id)?.state)
        assertEquals(2, events(fixture.id).size)
        assertLatestAnalysisEvents(fixture.id, fixture.owner, fixture.revision)
        assertEquals(false, lifecycle.resolve(fixture.id, fixture.owner))
        assertEquals(2, events(fixture.id).size)
    }

    @Test
    fun configurationChangeFansOutOnlyToActiveOwnedSnippetsAndNoOpDoesNotEnqueue() {
        val owner = newOwner()
        val first = seedActive(owner)
        val second = seedActive(owner)
        val pending = seedPending(owner)
        val other = seedActive()
        val deleted = seedActive(owner)
        persistence.deleteSnippetMetadata(deleted.id, deleted.revision)
        val before = allEventIds()
        val format = changedRules()
        configs.updateFormatConfig(owner, format)
        val formatRevision = configs.getFormatSnapshot(owner).revision
        for (fixture in listOf(first, second)) {
            val added = events(fixture.id).filter { it.id !in before }
            assertEquals(1, added.size)
            assertEquals(AnalysisEventType.FORMAT, added.single().type)
            assertEquals(owner, added.single().owner)
            assertEquals(fixture.revision, added.single().sourceRevision)
            assertEquals(formatRevision, added.single().configRevision)
        }
        for (fixture in listOf(pending, other, deleted)) {
            assertTrue(events(fixture.id).all { it.id in before })
        }
        assertEquals(2, (allEventIds() - before).size)
        val afterFormat = allEventIds()
        configs.updateFormatConfig(owner, format)
        assertEquals(afterFormat, allEventIds())
        assertEquals(formatRevision, configs.getFormatSnapshot(owner).revision)

        val lint = changedRules()
        configs.updateLintConfig(owner, lint)
        val lintRevision = configs.getLintSnapshot(owner).revision
        for (fixture in listOf(first, second)) {
            val added = events(fixture.id).filter { it.id !in afterFormat }
            assertEquals(1, added.size)
            assertEquals(AnalysisEventType.LINT, added.single().type)
            assertEquals(owner, added.single().owner)
            assertEquals(fixture.revision, added.single().sourceRevision)
            assertEquals(lintRevision, added.single().configRevision)
        }
        assertEquals(2, (allEventIds() - afterFormat).size)
        val afterLint = allEventIds()
        configs.updateLintConfig(owner, lint)
        assertEquals(afterLint, allEventIds())
        assertEquals(lintRevision, configs.getLintSnapshot(owner).revision)
    }

    @Test
    fun sourceReplacementEnqueuesThreeEventsWithNewRevisionAndTrustedOwner() {
        val fixture = seedActive()
        val before = allEventIds()
        val revision = replaceSource(fixture)
        val added = events(fixture.id).filter { it.id !in before }
        assertEquals(3, added.size)
        assertEquals(AnalysisEventType.entries.toSet(), added.map { it.type }.toSet())
        assertTrue(added.all { it.owner == fixture.owner && it.sourceRevision == revision })
        assertEquals(null, added.single { it.type == AnalysisEventType.TEST_EXECUTION }.configRevision)
        assertLatestAnalysisEvents(fixture.id, fixture.owner, revision)
        assertEquals(revision, currentSource(fixture.id))
        val after = allEventIds()
        val conflict = assertFailsWith<ResponseStatusException> { replaceSource(fixture) }
        assertEquals(409, conflict.statusCode.value())
        assertEquals(after, allEventIds())
        assertEquals(revision, currentSource(fixture.id))
    }

    @Test
    fun failedOutboxInsertRollsBackActivation() {
        val fixture = seedPending()
        // Inject a database failure only inside this transaction. The DDL and
        // business modification both roll back when the outbox insert fails.
        assertFailsWith<DataIntegrityViolationException> {
            TransactionTemplate(transactionManager).execute {
                jdbc.execute("ALTER TABLE analysis_outbox ADD CONSTRAINT v11_test_reject_event CHECK (snippet_id <> '${fixture.id}'::uuid)")
                lifecycle.activate(fixture.id, fixture.owner)
            }
        }
        assertEquals("PENDING_REGISTRATION", lifecycle.get(fixture.id)?.state)
        assertEquals(emptyList(), events(fixture.id))
        assertTrue(lifecycle.activate(fixture.id, fixture.owner))
        assertEquals(2, events(fixture.id).size)
    }

    @Test
    fun sourceUpdateAndOutboxRowsRollBackTogether() {
        val fixture = seedActive()
        val before = allEventIds()
        assertFailsWith<IllegalStateException> {
            TransactionTemplate(transactionManager).execute {
                replaceSource(fixture)
                assertEquals(3, (allEventIds() - before).size)
                error("Force source transaction rollback")
            }
        }
        assertEquals(fixture.revision, currentSource(fixture.id))
        assertEquals(before, allEventIds())
    }

    @Test
    fun configurationRevisionAndOutboxRowsRollBackTogether() {
        val fixture = seedActive()
        val before = allEventIds()
        val original = configs.getFormatSnapshot(fixture.owner)
        assertFailsWith<IllegalStateException> {
            TransactionTemplate(transactionManager).execute {
                configs.updateFormatConfig(fixture.owner, changedRules())
                assertEquals(1, (allEventIds() - before).size)
                error("Force configuration transaction rollback")
            }
        }
        assertEquals(original, configs.getFormatSnapshot(fixture.owner))
        assertEquals(before, allEventIds())
    }

    @Test
    fun concurrentSourceAndConfigurationChangesAlwaysEnqueueFinalRevisionCombination() {
        // Repeated races exercise both possible lock acquisition orders.
        repeat(4) { iteration ->
            val fixture = seedActive()
            val oldFormat = configs.getFormatSnapshot(fixture.owner).revision
            val oldLint = configs.getLintSnapshot(fixture.owner).revision
            race(
                { replaceSource(fixture) },
                {
                    if (iteration % 2 == 0) {
                        configs.updateFormatConfig(fixture.owner, changedRules())
                    } else {
                        configs.updateLintConfig(fixture.owner, changedRules())
                    }
                },
            )
            val latest = currentSource(fixture.id)
            assertNotEquals(fixture.revision, latest)
            if (iteration % 2 == 0) {
                assertNotEquals(oldFormat, configs.getFormatSnapshot(fixture.owner).revision)
            } else {
                assertNotEquals(oldLint, configs.getLintSnapshot(fixture.owner).revision)
            }
            assertLatestAnalysisEvents(fixture.id, fixture.owner, latest)
            assertEquals(1, events(fixture.id).count {
                it.type == AnalysisEventType.TEST_EXECUTION && it.sourceRevision == latest
            })
        }
    }

    @Test
    fun concurrentActivationAndConfigurationUpdateAlwaysEnqueueCurrentRevision() {
        repeat(4) {
            val fixture = seedPending()
            race(
                { assertTrue(lifecycle.activate(fixture.id, fixture.owner)) },
                { configs.updateFormatConfig(fixture.owner, changedRules()) },
            )
            assertEquals("ACTIVE", lifecycle.get(fixture.id)?.state)
            assertLatestAnalysisEvents(fixture.id, fixture.owner, fixture.revision)
        }
    }

    @Test
    fun businessOperationsReachRealRedisAndCommitCurrentResults() {
        val owner = newOwner()
        val jwt = Jwt.withTokenValue("test").header("alg", "test")
            .subject(owner).claim("test/user", true).build()
        val oldSource = "println(1);"
        val newSource = "println(2);"
        Mockito.`when`(engine.validate(oldSource, "1.0"))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.`when`(engine.validate(newSource, "1.0"))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        val id = UUID.fromString(snippetService.createSnippet(
            SnippetCreateRequest("V11 pipeline test", null, oldSource, "PrintScript", "1.0"), jwt,
        ).id)
        assertEquals(2, events(id).size)
        val oldRevision = currentSource(id)
        val test = testPersistence.createTest(id, TestCreateRequest("Expected output", emptyList(), listOf("2")))
        Mockito.`when`(auth.getPermission(id, jwt)).thenReturn(
            PermissionCheckResponse(id, owner, "OWNER", true, true, true)
        )
        snippetService.updateSnippet(id, SnippetUIUpdateRequest(newSource), jwt)
        val revision = currentSource(id)
        assertNotEquals(oldRevision, revision)
        assertEquals(5, events(id).size)
        val snippet = snippets.findByIdWithLanguage(id)!!
        Mockito.doReturn(newSource).`when`(assets).getAsset(snippet.assetKey)
        Mockito.`when`(engine.format(newSource, "1.0", emptyMap()))
            .thenReturn(FormatResponse(true, "formatted latest source", emptyList()))
        Mockito.`when`(engine.lint(newSource, "1.0", emptyMap()))
            .thenReturn(LintResponse(true, true, emptyList(), emptyList()))
        Mockito.`when`(engine.execute(newSource, "1.0", emptyList()))
            .thenReturn(ExecutionResponse(true, listOf("2"), emptyList()))

        val stream = "v11-${UUID.randomUUID()}"
        val group = "v11-workers-${UUID.randomUUID()}"
        val deadLetter = "$stream-dead-letter"
        val publisher = AnalysisEventPublisher(redisTemplate, stream)
        // Schedulers are disabled: explicitly run the real relay and consumer.
        AnalysisOutboxRelay(outbox, publisher, 25, 30_000).relay()
        val operations = redisTemplate.opsForStream<String, String>()
        operations.createGroup(stream, ReadOffset.from("0-0"), group)
        assertTrue(events(id).all { it.state == "PUBLISHED" })
        val consumer = AnalysisEventConsumer(redisTemplate, processor, stream, group, deadLetter, 60_000, 10)
        consumer.consume()
        assertEquals(0L, operations.pending(stream, group)!!.totalPendingMessages)
        assertEquals("formatted latest source", logs.getFormattedVersion(id, owner, revision))
        assertEquals("valid", logs.getLatestLintStatus(id, owner, revision).status)
        assertEquals("passed", logs.getTestExecutionHistory(test.id).single().status)
        assertEquals(1, logCount(id, "format"))
        assertEquals(1, logCount(id, "lint"))
        assertEquals(1, logCount(id, "test_execution"))
        events(id).forEach { event ->
            val state = jdbc.queryForObject(
                "SELECT state FROM analysis_event_processing WHERE event_id=?", String::class.java, event.id,
            )
            assertEquals(if (event.sourceRevision == oldRevision) "SKIPPED" else "COMPLETED", state)
        }
        Mockito.verify(engine, Mockito.times(1)).format(newSource, "1.0", emptyMap())
        Mockito.verify(engine, Mockito.times(1)).lint(newSource, "1.0", emptyMap())
        Mockito.verify(engine, Mockito.times(1)).execute(newSource, "1.0", emptyList())
        consumer.consume()
        assertEquals(1, logCount(id, "format"))
    }

    private fun updateJwt(fixture: Fixture, writable: Boolean = true): Jwt {
        val jwt = Jwt.withTokenValue("test-update").header("alg", "test")
            .subject(fixture.owner).claim("test/user", true).build()
        Mockito.`when`(auth.getPermission(fixture.id, jwt)).thenReturn(
            PermissionCheckResponse(fixture.id, fixture.owner, if (writable) "OWNER" else "READ", true, writable, writable)
        )
        return jwt
    }

    @Test
    fun metadataOnlyUpdateKeepsRevisionLogsAndEvents() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val old = snippets.findByIdWithLanguage(fixture.id)!!
        logs.logLinting(old, emptyList(), configs.getLintSnapshot(fixture.owner))
        logs.logFormatting(old, "formatted", "{}", configs.getFormatSnapshot(fixture.owner))
        val before = allEventIds()
        snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(name = "  Renamed  ", description = "Notes"), jwt)
        val changed = snippets.findByIdWithLanguage(fixture.id)!!
        assertEquals("Renamed", changed.name)
        assertEquals("Notes", changed.description)
        assertEquals(old.sourceRevision, changed.sourceRevision)
        assertEquals(old.codeUrl, changed.codeUrl)
        assertEquals(old.version, changed.version)
        assertEquals("valid", logs.getLatestLintStatus(fixture.id, fixture.owner, fixture.revision).status)
        assertEquals("formatted", logs.getFormattedVersion(fixture.id, fixture.owner, fixture.revision))
        snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(description = "  "), jwt)
        assertEquals(null, snippets.findByIdWithLanguage(fixture.id)!!.description)
        // Submitting the already-selected language and version is a no-op.
        snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(languageName = "PrintScript", version = "1.0"), jwt)
        assertEquals(fixture.revision, currentSource(fixture.id))
        assertEquals(before, allEventIds())
        Mockito.verifyNoInteractions(engine)
        Mockito.verify(assets, Mockito.never()).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.verify(assets, Mockito.never()).getAsset(Mockito.anyString())
    }

    @Test
    fun combinedUpdateCommitsMetadataRevisionAndEvents() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val source = "println(42);"
        val before = allEventIds()
        Mockito.`when`(engine.validate(source, "1.1")).thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(
            content = source, name = "Changed", description = "New details", languageName = "PrintScript", version = "1.1",
        ), jwt)
        val updated = snippets.findByIdWithLanguage(fixture.id)!!
        assertNotEquals(fixture.revision, updated.sourceRevision)
        assertEquals("Changed", updated.name)
        assertEquals("New details", updated.description)
        assertEquals("PrintScript", updated.language.name)
        assertEquals("1.1", updated.version)
        Mockito.verify(engine).validate(source, "1.1")
        Mockito.verify(assets).storeAsset(updated.assetKey, source)
        val added = events(fixture.id).filter { it.id !in before }
        assertEquals(3, added.size)
        assertEquals(AnalysisEventType.entries.toSet(), added.map { it.type }.toSet())
        assertTrue(added.all { it.owner == fixture.owner && it.sourceRevision == updated.sourceRevision })
        assertLatestAnalysisEvents(fixture.id, fixture.owner, updated.sourceRevision)
    }

    @Test
    fun versionOnlyUpdateRevalidatesStoredSourceAndEnqueuesEvents() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val old = snippets.findByIdWithLanguage(fixture.id)!!
        val source = "println(7);"
        val before = allEventIds()
        Mockito.doReturn(source).`when`(assets).getAsset(old.assetKey)
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.`when`(engine.validate(source, "1.1")).thenReturn(ValidationResponse(true, emptyList()))
        snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(version = "1.1"), jwt)
        val updated = snippets.findByIdWithLanguage(fixture.id)!!
        assertEquals("1.1", updated.version)
        assertNotEquals(old.sourceRevision, updated.sourceRevision)
        assertNotEquals(old.assetKey, updated.assetKey)
        assertEquals(old.name, updated.name)
        Mockito.verify(engine).validate(source, "1.1")
        Mockito.verify(assets).getAsset(old.assetKey)
        Mockito.verify(assets).storeAsset(updated.assetKey, source)
        val added = events(fixture.id).filter { it.id !in before }
        assertEquals(3, added.size)
        assertTrue(added.all { it.sourceRevision == updated.sourceRevision })
    }

    @Test
    fun invalidCombinedUpdateDoesNotChangeStoredState() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val old = snippets.findByIdWithLanguage(fixture.id)!!
        val before = allEventIds()
        val diagnostic = ValidationError("Invalid code", 1, 2, "syntax")
        Mockito.`when`(engine.validate("broken", "1.1"))
            .thenReturn(ValidationResponse(false, listOf(diagnostic)))
        val error = assertFailsWith<SnippetValidationException> {
            snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(content = "broken", name = "Must not change", version = "1.1"), jwt)
        }
        assertEquals(listOf(diagnostic), error.errors)
        val current = snippets.findByIdWithLanguage(fixture.id)!!
        assertEquals(old.name, current.name)
        assertEquals(old.version, current.version)
        assertEquals(old.sourceRevision, current.sourceRevision)
        assertEquals(old.codeUrl, current.codeUrl)
        assertEquals(before, allEventIds())
        Mockito.verify(assets, Mockito.never()).storeAsset(Mockito.anyString(), Mockito.anyString())
    }

    @Test
    fun unsupportedLanguageOrVersionRejectsUpdate() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val before = allEventIds()
        for (request in listOf(SnippetUIUpdateRequest(languageName = "Python"), SnippetUIUpdateRequest(version = "2.0"))) {
            val error = assertFailsWith<ResponseStatusException> { snippetService.updateSnippet(fixture.id, request, jwt) }
            assertEquals(400, error.statusCode.value())
        }
        assertEquals(fixture.revision, currentSource(fixture.id))
        assertEquals(before, allEventIds())
        Mockito.verifyNoInteractions(engine)
    }

    @Test
    fun readOnlyCannotEditMetadataOrContent() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture, writable = false)
        val before = allEventIds()
        for (request in listOf(SnippetUIUpdateRequest(name = "Forbidden"), SnippetUIUpdateRequest(content = "println(9);"))) {
            val error = assertFailsWith<ResponseStatusException> { snippetService.updateSnippet(fixture.id, request, jwt) }
            assertEquals(403, error.statusCode.value())
        }
        assertEquals(fixture.revision, currentSource(fixture.id))
        assertEquals(before, allEventIds())
        Mockito.verifyNoInteractions(engine)
    }

    @Test
    fun staleMetadataUpdateCannotOverwriteNewerSource() {
        val fixture = seedActive()
        val latest = replaceSource(fixture)
        val before = allEventIds()
        val error = assertFailsWith<ResponseStatusException> {
            persistence.updateMetadata(fixture.id, fixture.revision, SnippetMetadataUpdate.from(SnippetUIUpdateRequest(name = "Stale")))
        }
        assertEquals(409, error.statusCode.value())
        val current = snippets.findByIdWithLanguage(fixture.id)!!
        assertEquals(latest, current.sourceRevision)
        assertEquals("V11 fixture", current.name)
        assertEquals(before, allEventIds())
    }

    @Test
    fun outboxFailureRollsBackCombinedUpdate() {
        val fixture = seedActive()
        val jwt = updateJwt(fixture)
        val old = snippets.findByIdWithLanguage(fixture.id)!!
        val before = allEventIds()
        val source = "println(100);"
        Mockito.`when`(engine.validate(source, "1.1")).thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        assertFailsWith<DataIntegrityViolationException> {
            TransactionTemplate(transactionManager).execute {
                jdbc.execute("ALTER TABLE analysis_outbox ADD CONSTRAINT stage_a_reject_new_revision CHECK (snippet_id <> '${fixture.id}'::uuid OR source_revision = '${fixture.revision}'::uuid)")
                snippetService.updateSnippet(fixture.id, SnippetUIUpdateRequest(content = source, name = "Must roll back", description = "New", version = "1.1"), jwt)
            }
        }
        val current = snippets.findByIdWithLanguage(fixture.id)!!
        assertEquals(old.name, current.name)
        assertEquals(old.description, current.description)
        assertEquals(old.version, current.version)
        assertEquals(old.sourceRevision, current.sourceRevision)
        assertEquals(old.codeUrl, current.codeUrl)
        assertEquals(before, allEventIds())
    }


    private fun complianceJwt(owner: String): Jwt = Jwt.withTokenValue("test")
        .header("alg", "test").subject(owner).claim("test/user", true).build()

    private fun allowListing(jwt: Jwt, vararg fixtures: Pair<Fixture, String>) {
        Mockito.`when`(auth.getAccessibleSnippets(jwt)).thenReturn(fixtures.map { (fixture, permission) ->
            SnippetPermissionInformation(fixture.id, fixture.owner, null, null, permission)
        })
    }

    private fun markCompliance(fixture: Fixture, valid: Boolean) {
        configs.updateLintConfig(fixture.owner, changedRules())
        val snippet = snippets.findByIdWithLanguage(fixture.id)!!
        val violations = if (valid) emptyList() else listOf(
            com.snippetsearcher.snippet.dto.validation.ValidationError("invalid", 1, 1, "test-rule"),
        )
        logs.logLinting(snippet, violations, configs.getLintSnapshot(fixture.owner))
    }

    @Test
    fun complianceSortOrdersAllMatchesBeforePagination() {
        val owner = newOwner()
        val jwt = complianceJwt(owner)
        val invalid = seedActive(owner)
        val pending = seedActive(owner)
        val valid = seedActive(owner)
        markCompliance(invalid, false)
        markCompliance(valid, true)
        allowListing(jwt, invalid to "OWNER", pending to "OWNER", valid to "OWNER")
        fun page(p: Int, direction: String) = snippetService.listSnippets(
            jwt, p, 1, null, null, "all", "all", "compliance", direction,
        )
        for ((direction, expected) in listOf("asc" to listOf(valid, pending, invalid), "desc" to listOf(invalid, pending, valid))) {
            expected.forEachIndexed { index, fixture ->
                val result = page(index, direction)
                assertEquals(3L, result.count)
                assertEquals(fixture.id, result.snippets.single().id)
            }
        }
        assertEquals(emptyList(), page(3, "asc").snippets)
        assertEquals(emptyList(), snippetService.listSnippets(jwt, Int.MAX_VALUE, 100, null, null, "all", "all", "compliance", "asc").snippets)
    }

    @Test
    fun complianceSortRespectsScopeFiltersAndActiveOwnership() {
        val owner = newOwner()
        val jwt = complianceJwt(owner)
        val owned = seedActive(owner)
        val shared = seedActive()
        val pendingRegistration = seedPending(owner)
        val inaccessible = seedActive()
        val wrongOwner = seedActive()
        markCompliance(owned, false)
        markCompliance(shared, true)
        markCompliance(inaccessible, true)
        jdbc.update("UPDATE snippet SET name=? WHERE id=?", "Search target", shared.id)
        Mockito.`when`(auth.getAccessibleSnippets(jwt)).thenReturn(listOf(
            SnippetPermissionInformation(owned.id, owner, null, null, "OWNER"),
            SnippetPermissionInformation(shared.id, shared.owner, null, null, "READ"),
            SnippetPermissionInformation(pendingRegistration.id, owner, null, null, "OWNER"),
            SnippetPermissionInformation(wrongOwner.id, owner, null, null, "READ"),
        ))
        fun listing(scope: String, compliance: String, name: String? = null, language: String? = null) =
            snippetService.listSnippets(jwt, 0, 10, name, language, scope, compliance, "compliance", "asc")
        assertEquals(listOf(shared.id, owned.id), listing("all", "all").snippets.map { it.id })
        assertEquals(listOf(shared.id), listing("shared", "valid", "search", "printscript").snippets.map { it.id })
        assertEquals(listOf(owned.id), listing("owned", "invalid").snippets.map { it.id })
        assertEquals(0L, listing("shared", "invalid").count)
        assertEquals(0L, listing("all", "all", language = "unsupported").count)
        assertEquals(0L, listing("all", "all", name = "no match").count)
    }

    @Test
    fun complianceSortIgnoresObsoleteSourceAndConfigurationResults() {
        val owner = newOwner()
        val jwt = complianceJwt(owner)
        val changed = seedActive(owner)
        val current = seedActive(owner)
        markCompliance(changed, false)
        val staleConfig = configs.getLintSnapshot(owner)
        configs.updateLintConfig(owner, AnalysisConfigRequest(emptyMap()))
        // Persist a late result with an obsolete config revision, deliberately bypassing
        // the normal finalizer to exercise the read-side revision guard.
        logs.logLinting(snippets.findByIdWithLanguage(changed.id)!!, emptyList(), staleConfig)
        val oldSource = snippets.findByIdWithLanguage(changed.id)!!
        replaceSource(changed)
        logs.logLinting(oldSource, emptyList(), configs.getLintSnapshot(owner))
        logs.logLinting(snippets.findByIdWithLanguage(current.id)!!, emptyList(), configs.getLintSnapshot(owner))
        allowListing(jwt, changed to "OWNER", current to "OWNER")
        val result = snippetService.listSnippets(jwt, 0, 10, null, null, "all", "all", "compliance", "asc")
        assertEquals(listOf(current.id, changed.id), result.snippets.map { it.id })
        assertEquals(listOf("valid", "pending"), result.snippets.map { it.compliance })
        val pending = snippetService.listSnippets(jwt, 0, 10, null, null, "all", "pending", "compliance", "asc")
        assertEquals(listOf(changed.id), pending.snippets.map { it.id })
    }

    @Test
    fun complianceSortUsesStableTieOrderAndEmptyPermissions() {
        val owner = newOwner()
        val jwt = complianceJwt(owner)
        val older = seedActive(owner)
        val newer = seedActive(owner)
        jdbc.update("UPDATE snippet SET created_at=? WHERE id=?", LocalDateTime.of(2020, 1, 1, 0, 0), older.id)
        jdbc.update("UPDATE snippet SET created_at=? WHERE id=?", LocalDateTime.of(2021, 1, 1, 0, 0), newer.id)
        allowListing(jwt, older to "OWNER", newer to "OWNER")
        for (direction in listOf("asc", "desc")) {
            val result = snippetService.listSnippets(jwt, 0, 10, null, null, "all", "all", "compliance", direction)
            assertEquals(listOf(newer.id, older.id), result.snippets.map { it.id })
        }
        allowListing(jwt)
        assertEquals(0L, snippetService.listSnippets(jwt, 0, 10, null, null, "all", "all", "compliance", "asc").count)
    }

    private fun newOwner() = "owner-${UUID.randomUUID()}"

    private fun seedPending(owner: String = newOwner()): Fixture {
        val id = UUID.randomUUID()
        val revision = UUID.randomUUID()
        val now = LocalDateTime.now()
        lifecycle.create(Snippet(
            id = id, name = "V11 fixture", codeUrl = "/v1/asset/snippets/revision-$revision.ps",
            sourceRevision = revision, language = languages.findByName("PrintScript")!!,
            description = null, version = "1.0", createdAt = now, updatedAt = now,
        ), owner)
        return Fixture(id, owner, revision)
    }

    private fun seedActive(owner: String = newOwner()): Fixture = seedPending(owner).also {
        assertTrue(lifecycle.activate(it.id, it.owner))
    }

    private fun changedRules() = AnalysisConfigRequest(mapOf(
        "enforce-spacing-around-equals" to JsonNodeFactory.instance.booleanNode(true),
    ))

    private fun replaceSource(fixture: Fixture): UUID {
        val revision = UUID.randomUUID()
        persistence.replaceSource(fixture.id, fixture.revision, revision, "/v1/asset/snippets/revision-$revision.ps")
        return revision
    }

    private fun currentSource(id: UUID): UUID = jdbc.queryForObject(
        "SELECT source_revision FROM snippet WHERE id=?", UUID::class.java, id,
    )!!

    private fun events(id: UUID): List<QueuedEvent> = jdbc.query("""
        SELECT event_id,event_type,user_id,source_revision,config_revision,state
        FROM analysis_outbox WHERE snippet_id=? ORDER BY created_at,event_id
    """.trimIndent(), { row, _ ->
        QueuedEvent(
            row.getObject("event_id", UUID::class.java),
            AnalysisEventType.valueOf(row.getString("event_type")),
            row.getString("user_id"),
            row.getObject("source_revision", UUID::class.java),
            row.getObject("config_revision", UUID::class.java),
            row.getString("state"),
        )
    }, id)

    private fun allEventIds(): Set<UUID> = jdbc.queryForList(
        "SELECT event_id FROM analysis_outbox", UUID::class.java,
    ).map { requireNotNull(it) }.toSet()

    private fun assertLatestAnalysisEvents(id: UUID, owner: String, source: UUID) {
        val queued = events(id)
        val format = configs.getFormatSnapshot(owner).revision
        val lint = configs.getLintSnapshot(owner).revision
        assertTrue(queued.any {
            it.type == AnalysisEventType.FORMAT && it.owner == owner &&
                it.sourceRevision == source && it.configRevision == format
        }, "Missing FORMAT event for final source/configuration revisions")
        assertTrue(queued.any {
            it.type == AnalysisEventType.LINT && it.owner == owner &&
                it.sourceRevision == source && it.configRevision == lint
        }, "Missing LINT event for final source/configuration revisions")
    }

    private fun logCount(id: UUID, tag: String): Int = jdbc.queryForObject("""
        SELECT count(*) FROM log l JOIN tag t ON t.id=l.tag_id
        WHERE l.snippet_id=? AND t.name=?
    """.trimIndent(), Int::class.java, id, tag)!!

    private fun race(first: () -> Unit, second: () -> Unit) {
        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val a = executor.submit {
                barrier.await(10, TimeUnit.SECONDS)
                first()
            }
            val b = executor.submit {
                barrier.await(10, TimeUnit.SECONDS)
                second()
            }
            a.get(15, TimeUnit.SECONDS)
            b.get(15, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    companion object {
        @Container @JvmField
        val postgres = PostgreSQLContainer("postgres:16.6-alpine")
        @Container @JvmField
        val redis = GenericContainer<Nothing>(DockerImageName.parse("redis:7-alpine"))
            .apply { withExposedPorts(6379) }

        @DynamicPropertySource @JvmStatic
        fun infrastructure(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.data.redis.host", redis::getHost)
            registry.add("spring.data.redis.port") { redis.getMappedPort(6379) }
        }
    }
}
