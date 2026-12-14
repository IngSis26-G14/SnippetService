package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisPersistenceService
import com.snippetsearcher.snippet.service.LogService
import com.snippetsearcher.snippet.service.SnippetAnalysisService
import com.snippetsearcher.snippet.service.SnippetService
import com.snippetsearcher.snippet.messaging.AnalysisEventProcessor
import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.messaging.AnalysisEventPublisher
import com.snippetsearcher.snippet.messaging.AnalysisOutboxRepository
import com.snippetsearcher.snippet.messaging.AnalysisOutboxRelay
import org.springframework.data.redis.connection.stream.RecordId
import com.snippetsearcher.snippet.service.AnalysisProcessor
import com.snippetsearcher.snippet.controller.FormatPreviewController
import com.snippetsearcher.snippet.dto.FormatPreviewRequest
import com.snippetsearcher.snippet.dto.validation.FormatResponse
import com.snippetsearcher.snippet.dto.validation.LintResponse
import org.springframework.jdbc.core.JdbcTemplate
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.AfterEach
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import tools.jackson.databind.node.JsonNodeFactory
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(properties = [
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
])
class SnippetServiceApplicationTests {
    @AfterEach
    fun clearDisposableOutboxRows() {
        jdbc.update("DELETE FROM analysis_outbox")
    }
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @Autowired lateinit var lifecycle: com.snippetsearcher.snippet.service.OwnershipLifecycle
    @Autowired lateinit var testPersistence: com.snippetsearcher.snippet.service.TestPersistenceService
    @Autowired lateinit var snippetPersistence: com.snippetsearcher.snippet.service.SnippetPersistenceService
    @Autowired lateinit var sharing: com.snippetsearcher.snippet.service.SharingService
    @Autowired lateinit var execution: com.snippetsearcher.snippet.service.SnippetExecutionService
    @Autowired lateinit var eventProcessor: AnalysisEventProcessor
    @Autowired lateinit var snippets: SnippetRepository
    @Autowired lateinit var downloads: SnippetAnalysisService
    @Autowired lateinit var service: SnippetService
    @Autowired lateinit var analysis: AnalysisPersistenceService
    @Autowired lateinit var logs: LogService
    @Autowired lateinit var configs: AnalysisConfigService
    @Autowired lateinit var outbox: AnalysisOutboxRepository
    @MockitoBean lateinit var publisher: AnalysisEventPublisher
    @MockitoBean lateinit var auth: AuthServiceClient
    @MockitoBean lateinit var engine: PrintScriptServiceClient
    @MockitoSpyBean lateinit var assets: AssetServiceClient

    private val jwt = Jwt.withTokenValue("test").header("alg", "test").subject("owner").claim("test/user", true).build()

    private fun create(name: String): UUID {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        return UUID.fromString(service.createSnippet(
            SnippetCreateRequest(name, null, "println(1);", "PrintScript", "1.0"), jwt,
        ).id)
    }

    @Test
    fun concurrentActivationStillReturnsCreated() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.doAnswer { invocation ->
            val id = invocation.getArgument<UUID>(0)
            assertEquals(true, lifecycle.activate(id, "owner"))
            Unit
        }.`when`(auth).registerSnippet(Mockito.any(UUID::class.java) ?: UUID.randomUUID(), Mockito.eq("owner") ?: "owner")
        val created = service.createSnippet(
            SnippetCreateRequest("concurrent activation", null, "println(1);", "PrintScript", "1.0"), jwt,
        )
        assertEquals("ACTIVE", lifecycle.get(UUID.fromString(created.id))?.state)
    }

    @Test
    fun creationHttpResponsesAndOwnerOnlyStatus() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        val payload = """{"name":"http create","code":"println(1);","languageName":"PrintScript","version":"1.0"}"""
        val created = mvc.perform(post("/snippets").with(jwt().jwt(jwt))
            .contentType("application/json").content(payload)).andReturn().response
        assertEquals(201, created.status)
        val activeId = Regex("\"id\":\"([^\"]+)\"").find(created.contentAsString)!!.groupValues[1]
        assertEquals("{\"id\":\"$activeId\"}", created.contentAsString)
        val activeStatus = mvc.perform(get("/snippets/$activeId/status").with(jwt().jwt(jwt)))
            .andReturn().response
        assertEquals(200, activeStatus.status)
        assertEquals(true, activeStatus.contentAsString.contains("\"status\":\"ACTIVE\""))
        val otherJwt = Jwt.withTokenValue("other").header("alg", "test").subject("other")
            .claim("test/user", true).build()
        assertEquals(404, mvc.perform(get("/snippets/$activeId/status").with(jwt().jwt(otherJwt)))
            .andReturn().response.status)

        Mockito.doThrow(IllegalStateException("remote unavailable"))
            .`when`(auth).registerSnippet(Mockito.any(UUID::class.java) ?: UUID.randomUUID(), Mockito.eq("owner") ?: "owner")
        val accepted = mvc.perform(post("/snippets").with(jwt().jwt(jwt))
            .contentType("application/json").content(payload)).andReturn().response
        assertEquals(202, accepted.status)
        val pendingId = Regex("\"id\":\"([^\"]+)\"").find(accepted.contentAsString)!!.groupValues[1]
        assertEquals("PENDING_REGISTRATION", lifecycle.get(UUID.fromString(pendingId))?.state)
        assertEquals(true, accepted.contentAsString.contains("\"status\":\"PENDING_REGISTRATION\""))
        val pendingStatus = mvc.perform(get("/snippets/$pendingId/status").with(jwt().jwt(jwt)))
            .andReturn().response
        assertEquals(200, pendingStatus.status)
        assertEquals(true, pendingStatus.contentAsString.contains("\"status\":\"PENDING_REGISTRATION\""))
        assertEquals(401, mvc.perform(get("/snippets/$pendingId/status")).andReturn().response.status)
    }

    @Test
    fun delayedRemoteFailuresCannotOverwriteCompletedOperations() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.doAnswer { invocation ->
            val id = invocation.getArgument<UUID>(0)
            lifecycle.activate(id, "owner")
            throw IllegalStateException("lost registration response")
        }.`when`(auth).registerSnippet(Mockito.any(UUID::class.java) ?: UUID.randomUUID(), Mockito.eq("owner") ?: "owner")
        val id = UUID.fromString(service.createSnippet(
            SnippetCreateRequest("lost registration response", null, "println(1);", "PrintScript", "1.0"), jwt,
        ).id)
        assertEquals(0, lifecycle.get(id)?.attempts)
        assertNull(jdbc.queryForObject("SELECT last_error FROM snippet_ownership_lifecycle WHERE snippet_id=?", String::class.java, id))
        allowOwner(id)
        Mockito.doAnswer { invocation ->
            lifecycle.deleted(invocation.getArgument(0), "owner")
            throw IllegalStateException("lost deletion response")
        }.`when`(auth).unregisterSnippet(id, "owner")
        service.deleteSnippet(id, jwt)
        assertEquals("DELETED", lifecycle.get(id)?.state)
        assertEquals(0, lifecycle.get(id)?.attempts)
        assertNull(jdbc.queryForObject("SELECT last_error FROM snippet_ownership_lifecycle WHERE snippet_id=?", String::class.java, id))
    }

    @Test
    fun registrationDelayIsClearedWhenDeletionBegins() {
        val id = create("retry reset")
        val old = lifecycle.get(id)!!.copy(state = "PENDING_REGISTRATION")
        jdbc.update("UPDATE snippet_ownership_lifecycle SET attempts=4,next_attempt_at=now()+interval '1 day',last_error='old' WHERE snippet_id=?", id)
        allowOwner(id)
        Mockito.doThrow(IllegalStateException("temporary deletion failure")).`when`(auth).unregisterSnippet(id, "owner")
        service.deleteSnippet(id, jwt)
        assertEquals("PENDING_DELETION", lifecycle.get(id)?.state)
        assertEquals(1, lifecycle.get(id)?.attempts)
        assertEquals(false, jdbc.queryForObject("SELECT next_attempt_at > now()+interval '1 hour' FROM snippet_ownership_lifecycle WHERE snippet_id=?", Boolean::class.java, id))
        lifecycle.fail(old, IllegalStateException("late registration failure"))
        assertEquals(1, lifecycle.get(id)?.attempts)
    }

    @Test
    fun analysisRejectsAnotherOwnersConfigurationAndManualIdentity() {
        val id = create("ownership analysis")
        val revision = snippets.findByIdWithLanguage(id)!!.sourceRevision
        val foreignFormat = configs.getFormatSnapshot("other")
        val foreignLint = configs.getLintSnapshot("other")
        assertEquals(HttpStatus.CONFLICT, assertFailsWith<ResponseStatusException> {
            analysis.saveFormatting(id, revision, "formatted", "{}", foreignFormat)
        }.statusCode)
        assertEquals(HttpStatus.CONFLICT, assertFailsWith<ResponseStatusException> {
            analysis.saveLinting(id, revision, emptyList(), foreignLint)
        }.statusCode)
        allowOwner(id)
        jdbc.update("UPDATE snippet_ownership_lifecycle SET owner_id='other' WHERE snippet_id=?", id)
        try {
            assertEquals(HttpStatus.FORBIDDEN, assertFailsWith<ResponseStatusException> {
                downloads.formatSnippet(id, jwt)
            }.statusCode)
            assertEquals(HttpStatus.FORBIDDEN, assertFailsWith<ResponseStatusException> {
                downloads.lintSnippet(id, jwt)
            }.statusCode)
        } finally {
            jdbc.update("UPDATE snippet_ownership_lifecycle SET owner_id='owner' WHERE snippet_id=?", id)
        }
    }

    @Test
    fun deletionWaitsForAnalysisPersistenceAndNoResultSurvives() {
        val id = create("analysis deletion race")
        val revision = snippets.findByIdWithLanguage(id)!!.sourceRevision
        val config = configs.getLintSnapshot("owner")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { pool ->
            val analysisTask = pool.submit {
                TransactionTemplate(transactionManager).execute {
                    analysis.saveLinting(id, revision, emptyList(), config)
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertEquals(true, entered.await(10, TimeUnit.SECONDS))
            allowOwner(id)
            val deletionTask = pool.submit { service.deleteSnippet(id, jwt) }
            release.countDown()
            analysisTask.get(10, TimeUnit.SECONDS)
            deletionTask.get(10, TimeUnit.SECONDS)
        }
        assertEquals("DELETED", lifecycle.get(id)?.state)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM log WHERE snippet_id=?", Int::class.java, id))
    }

    @Test
    fun failedRegistrationCanBeReconciled() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doThrow(IllegalStateException("lost response"))
            .doNothing().`when`(auth).registerSnippet(Mockito.any(UUID::class.java) ?: UUID.randomUUID(), Mockito.eq("owner") ?: "owner")
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())

        val pending = assertFailsWith<com.snippetsearcher.snippet.service.PendingCreation> {
            service.createSnippet(SnippetCreateRequest("pending", null, "println(1);", "PrintScript", "1.0"), jwt)
        }
        val accepted = com.snippetsearcher.snippet.controller.SnippetController(service).pending(pending)
        assertEquals(HttpStatus.ACCEPTED, accepted.statusCode)
        assertEquals(pending.snippetId.toString(), accepted.body?.get("id"))
        assertEquals("PENDING_REGISTRATION", lifecycle.get(pending.snippetId)?.state)
        assertEquals("owner", lifecycle.get(pending.snippetId)?.owner)
        assertFailsWith<ResponseStatusException> { lifecycle.requireActive(pending.snippetId) }
        assertFailsWith<ResponseStatusException> { service.getSnippet(pending.snippetId, jwt) }
        assertFailsWith<ResponseStatusException> { execution.executeSnippet(pending.snippetId, emptyList(), jwt) }
        assertFailsWith<ResponseStatusException> { sharing.shareSnippet(pending.snippetId, "other@example.invalid", jwt) }

        // The first response may have been lost after AuthService committed.
        jdbc.update("UPDATE snippet_ownership_lifecycle SET next_attempt_at=now() WHERE snippet_id=?", pending.snippetId)
        race { com.snippetsearcher.snippet.service.OwnershipReconciler(lifecycle, auth, 25).reconcile() }
        assertEquals("ACTIVE", lifecycle.get(pending.snippetId)?.state)
        Mockito.verify(auth, Mockito.atLeast(2)).registerSnippet(pending.snippetId, "owner")
    }

    @Test
    fun permanentRegistrationConflictNeverActivates() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.doThrow(ResponseStatusException(HttpStatus.CONFLICT))
            .`when`(auth).registerSnippet(Mockito.any(UUID::class.java) ?: UUID.randomUUID(), Mockito.eq("owner") ?: "owner")

        val pending = assertFailsWith<com.snippetsearcher.snippet.service.PendingCreation> {
            service.createSnippet(SnippetCreateRequest("conflict", null, "println(1);", "PrintScript", "1.0"), jwt)
        }
        jdbc.update("UPDATE snippet_ownership_lifecycle SET next_attempt_at=now() WHERE snippet_id=?", pending.snippetId)
        com.snippetsearcher.snippet.service.OwnershipReconciler(lifecycle, auth, 25).reconcile()
        assertEquals("PENDING_REGISTRATION", lifecycle.get(pending.snippetId)?.state)
        assertEquals("owner", lifecycle.get(pending.snippetId)?.owner)
        assertEquals(2, lifecycle.get(pending.snippetId)?.attempts)
    }

    @Test
    fun failedUnregistrationLeavesATombstoneForAnOwnerRetry() {
        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        Mockito.doNothing().`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        val id = UUID.fromString(service.createSnippet(
            SnippetCreateRequest("delete", null, "println(1);", "PrintScript", "1.0"), jwt,
        ).id)
        testPersistence.createTest(id, TestCreateRequest("example"))
        analysis.saveLinting(id, snippets.findByIdWithLanguage(id)!!.sourceRevision,
            emptyList(), configs.getLintSnapshot("owner"))
        allowOwner(id)
        Mockito.doThrow(IllegalStateException("temporary outage"))
            .doNothing().`when`(auth).unregisterSnippet(id, "owner")

        service.deleteSnippet(id, jwt)
        assertEquals("PENDING_DELETION", lifecycle.get(id)?.state)
        assertNull(snippets.findByIdWithLanguage(id))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM test WHERE snippet_id=?", Int::class.java, id))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM log WHERE snippet_id=?", Int::class.java, id))
        val other = Jwt.withTokenValue("other").header("alg", "test").subject("other")
            .claim("test/user", true).build()
        assertEquals(HttpStatus.FORBIDDEN, assertFailsWith<ResponseStatusException> {
            service.deleteSnippet(id, other)
        }.statusCode)
        service.deleteSnippet(id, jwt)
        assertEquals("DELETED", lifecycle.get(id)?.state)
        service.deleteSnippet(id, jwt)
        assertEquals(false, lifecycle.activate(id, "owner"))
        eventProcessor.process(AnalysisEvent(type = AnalysisEventType.LINT, snippetId = id, userId = "owner"))
        assertFailsWith<ResponseStatusException> {
            testPersistence.createTest(id, TestCreateRequest("late"))
        }
        assertFailsWith<ResponseStatusException> {
            snippetPersistence.replaceSource(id, UUID.randomUUID(), UUID.randomUUID(), "/v1/asset/snippets/late.ps")
        }
        assertFailsWith<ResponseStatusException> {
            analysis.saveLinting(id, snippets.findByIdWithLanguage(id)?.sourceRevision ?: UUID.randomUUID(),
                emptyList(), configs.getLintSnapshot("owner"))
        }
    }

    @Test
    fun legacyResolutionUsesTheInternalOwnerAndBackgroundAnalysisIgnoresEventUser() {
        assertEquals("UNRESOLVED", lifecycle.get(unresolvedId)?.state)
        assertNull(lifecycle.get(unresolvedId)?.owner)
        val attempts = lifecycle.get(unresolvedId)!!.attempts
        jdbc.update("UPDATE snippet_ownership_lifecycle SET next_attempt_at=now() WHERE snippet_id=?", unresolvedId)
        com.snippetsearcher.snippet.service.OwnershipReconciler(lifecycle, auth, 25).reconcile()
        assertEquals("UNRESOLVED", lifecycle.get(unresolvedId)?.state)
        assertEquals(attempts + 1, lifecycle.get(unresolvedId)?.attempts)
        Mockito.`when`(auth.getSnippetOwner(unresolvedId)).thenReturn("owner")
        jdbc.update("UPDATE snippet_ownership_lifecycle SET next_attempt_at=now() WHERE snippet_id=?", unresolvedId)
        com.snippetsearcher.snippet.service.OwnershipReconciler(lifecycle, auth, 25).reconcile()
        assertEquals("owner", lifecycle.requireActive(unresolvedId))

        val snippet = snippets.findByIdWithLanguage(unresolvedId)!!
        Mockito.doReturn("println(1);").`when`(assets).getAsset(snippet.assetKey)
        Mockito.`when`(engine.format("println(1);", "1.0", emptyMap()))
            .thenReturn(FormatResponse(true, "formatted", emptyList()))
        eventProcessor.process(AnalysisEvent(
            type = AnalysisEventType.FORMAT, snippetId = unresolvedId, userId = "wrong-user",
        ))
        assertEquals("formatted", logs.getFormattedVersion(unresolvedId, "owner"))
        assertNull(logs.getFormattedVersion(unresolvedId, "wrong-user"))
    }

    @Test
    fun migratedSnippetDownloadsItsLegacyAsset() {
        lifecycle.resolve(legacyId, "owner")
        val migrated = snippets.findByIdWithLanguage(legacyId)!!
        assertEquals(legacyId, migrated.sourceRevision)
        assertEquals("$legacyId.ps", migrated.assetKey)
        Mockito.doReturn("legacy source").`when`(assets).getAsset("$legacyId.ps")
        allowOwner(legacyId)
        assertEquals("legacy source", downloads.downloadSnippet(legacyId, "original", jwt))
    }

    @Test
    fun competingUploadsKeepTheirBytesAndOnlyOneRevisionCommits() {
        val bytes = ConcurrentHashMap<String, String>()
        val uploads = CyclicBarrier(2)
        Mockito.doAnswer { invocation ->
            val key = invocation.getArgument<String>(0)
            val content = invocation.getArgument<String>(1)
            assertNull(bytes.putIfAbsent(key, content), "A revision key was reused")
            if (content != "original") uploads.await(10, TimeUnit.SECONDS)
            Unit
        }.`when`(assets).storeAsset(Mockito.anyString(), Mockito.anyString())
        Mockito.doAnswer { bytes.getValue(it.getArgument<String>(0)) }
            .`when`(assets).getAsset(Mockito.anyString())

        Mockito.`when`(engine.validate(Mockito.anyString(), Mockito.anyString()))
            .thenReturn(ValidationResponse(true, emptyList()))
        val created = service.createSnippet(SnippetCreateRequest("example", null, "original", "PrintScript", "1.1"), jwt)
        val id = UUID.fromString(created.id)
        val original = snippets.findByIdWithLanguage(id)!!
        assertEquals("original", assets.getAsset(original.assetKey))
        Mockito.verify(auth).registerSnippet(id, "owner")
        allowOwner(id)
        val formatSnapshot = configs.getFormatSnapshot("owner")
        val lintSnapshot = configs.getLintSnapshot("owner")

        analysis.saveFormatting(
            id,
            original.sourceRevision,
            "formatted",
            "{}",
            formatSnapshot,
        )

        analysis.saveLinting(
            id,
            original.sourceRevision,
            emptyList(),
            lintSnapshot,
        )

        val results = Executors.newFixedThreadPool(2).use { pool ->
            listOf("first", "second").map { content ->
                pool.submit<Pair<String, HttpStatus>> {
                    try {
                        service.updateSnippet(id, SnippetUIUpdateRequest(content), jwt)
                        content to HttpStatus.NO_CONTENT
                    } catch (ex: ResponseStatusException) {
                        content to HttpStatus.valueOf(ex.statusCode.value())
                    }
                }
            }.map { it.get(20, TimeUnit.SECONDS) }
        }
        val winner = results.single { it.second == HttpStatus.NO_CONTENT }.first
        assertEquals(1, results.count { it.second == HttpStatus.CONFLICT })
        val current = snippets.findByIdWithLanguage(id)!!
        assertNotEquals(original.sourceRevision, current.sourceRevision)
        assertEquals(winner, downloads.downloadSnippet(id, "original", jwt))
        assertEquals("original", assets.getAsset(original.assetKey))
        assertEquals(3, bytes.size)

        val stale = assertFailsWith<ResponseStatusException> {
            analysis.saveFormatting(
                id,
                original.sourceRevision,
                "late",
                "{}",
                formatSnapshot,
            )
        }
        assertEquals(HttpStatus.CONFLICT, stale.statusCode)
        assertNull(logs.getFormattedVersion(id, "owner"))
        assertEquals("pending", logs.getLatestLintStatus(id, "owner").status)
        analysis.saveFormatting(
            id,
            current.sourceRevision,
            "current",
            "{}",
            formatSnapshot,
        )
        assertEquals("current", logs.getFormattedVersion(id, "owner"))
        val newRules = AnalysisConfigRequest(
            rules = mapOf(
                "enforce-spacing-around-equals" to
                        JsonNodeFactory.instance.booleanNode(true)
            )
        )

        configs.updateFormatConfig("owner", newRules)

        val newSnapshot = configs.getFormatSnapshot("owner")

        assertNotEquals(
            formatSnapshot.revision,
            newSnapshot.revision,
        )

        val staleConfig = assertFailsWith<ResponseStatusException> {

            analysis.saveFormatting(
                id,
                current.sourceRevision,
                "outdated formatting",
                "{}",
                formatSnapshot,
            )
        }

        assertEquals(
            HttpStatus.CONFLICT,
            staleConfig.statusCode,
        )

        // Previous formatting is no longer current
        assertNull(
            logs.getFormattedVersion(id, "owner")
        )

// Persist formatting using the new revision
        analysis.saveFormatting(
            id,
            current.sourceRevision,
            "fresh formatting",
            """{"enforce-spacing-around-equals":true}""",
            newSnapshot,
        )

// New formatting is now available
        assertEquals(
            "fresh formatting",
            logs.getFormattedVersion(id, "owner"),
        )

// Saving the same configuration preserves its revision
        configs.updateFormatConfig("owner", newRules)

        assertEquals(
            newSnapshot.revision,
            configs.getFormatSnapshot("owner").revision,
        )

        val currentLintSnapshot =
            configs.getLintSnapshot("owner")

        analysis.saveLinting(
            id,
            current.sourceRevision,
            emptyList(),
            currentLintSnapshot,
        )

        assertEquals(
            "valid",
            logs.getLatestLintStatus(id, "owner").status,
        )

        val newLintRules = AnalysisConfigRequest(
            rules = mapOf(
                "identifier_format" to
                        JsonNodeFactory.instance.stringNode(
                            "snake case"
                        )
            )
        )

        configs.updateLintConfig(
            "owner",
            newLintRules,
        )

        assertEquals(
            "pending",
            logs.getLatestLintStatus(id, "owner").status,
        )

// Changing lint rules does not invalidate formatting
        assertEquals(
            "fresh formatting",
            logs.getFormattedVersion(id, "owner"),
        )

        val readerJwt = Jwt.withTokenValue("reader-token")
            .header("alg", "test")
            .subject("reader")
            .build()

        Mockito.`when`(
            auth.getPermission(id, readerJwt)
        ).thenReturn(
            PermissionCheckResponse(
                id,
                "reader",
                "READ",
                true,
                false,
                false,
            )
        )

        Mockito.`when`(
            auth.getAccessibleSnippets(readerJwt)
        ).thenReturn(
            listOf(
                SnippetPermissionInformation(
                    snippetId = id,
                    ownerId = "owner",
                    ownerEmail = null,
                    ownerName = null,
                    permission = "READ",
                )
            )
        )

        assertEquals(
            "fresh formatting",
            downloads.downloadSnippet(
                id,
                "formatted",
                readerJwt,
            ),
        )

        assertEquals(
            "pending",
            downloads.getLintStatus(
                id,
                readerJwt,
            ).status,
        )
    }

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var processor: AnalysisProcessor
    @Autowired lateinit var preview: FormatPreviewController

    @Test
    fun versionOneProcessingAndPreviewSendOnlyApplicableRules() {
        // The migrated fixture is unavailable until trusted ownership is resolved.
        lifecycle.resolve(legacyId, "owner")
        val owner = "owner"
        val snippet = snippets.findByIdWithLanguage(legacyId)!!
        val enabled = JsonNodeFactory.instance.booleanNode(true)
        configs.updateFormatConfig(owner, AnalysisConfigRequest(mapOf("if-brace-same-line" to enabled)))
        configs.updateLintConfig(owner, AnalysisConfigRequest(mapOf("mandatory-variable-or-literal-in-readInput" to enabled)))
        val formatted = FormatResponse(true, "formatted", emptyList())
        val linted = LintResponse(true, true, emptyList(), emptyList())
        Mockito.doReturn("stored").`when`(assets).getAsset(snippet.assetKey)
        Mockito.`when`(engine.format("stored", "1.0", emptyMap())).thenReturn(formatted)
        Mockito.`when`(engine.lint("stored", "1.0", emptyMap())).thenReturn(linted)
        Mockito.`when`(engine.format("preview", "1.0", emptyMap())).thenReturn(formatted)
        assertEquals(formatted, processor.format(snippet, owner))
        assertEquals(linted, processor.lint(snippet, owner))
        val human = Jwt.withTokenValue("test").header("alg", "test").subject(owner).claim("test/user", true).build()
        assertEquals(formatted, preview.formatContent(FormatPreviewRequest("preview", "1.0"), human))
        assertEquals("{}", jdbc.queryForObject("""
            SELECT d.data FROM data d JOIN log l ON l.id=d.log_id
            WHERE l.config_owner_id=? AND d.name='rules_applied'
        """.trimIndent(), String::class.java, owner))
    }

    @Test
    fun concurrentInitializationAndUpdates() {
        val user = UUID.randomUUID().toString()
        for ((table, snapshot) in listOf("format_config" to configs::getFormatSnapshot,
                                         "lint_config" to configs::getLintSnapshot)) {
            val initialized = race { snapshot(user) }
            assertEquals(initialized.first(), initialized.last())
            assertEquals(emptyMap(), initialized.first().rules)
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?", Int::class.java, user))
        }
        val before = configs.getFormatSnapshot(user)
        val requests = listOf(true, false).map {
            AnalysisConfigRequest(mapOf("enforce-spacing-around-equals" to JsonNodeFactory.instance.booleanNode(it)))
        }
        race { index -> configs.updateFormatConfig(user, requests[index]) }
        val committed = configs.getFormatSnapshot(user)
        assertNotEquals(before.revision, committed.revision)
        assertEquals(true, requests.any { it.rules == committed.rules })
        configs.updateFormatConfig(user, AnalysisConfigRequest(committed.rules))
        assertEquals(committed, configs.getFormatSnapshot(user))
    }

    private fun outboxEvent(type: AnalysisEventType = AnalysisEventType.FORMAT) = AnalysisEvent(
        type = type, snippetId = UUID.randomUUID(), userId = "owner",
        createdAt = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS),
        sourceRevision = UUID.randomUUID(),
        configRevision = if (type == AnalysisEventType.TEST_EXECUTION) null else UUID.randomUUID(),
    )

    private fun outboxState(id: UUID): String = jdbc.queryForObject(
        "SELECT state FROM analysis_outbox WHERE event_id=?", String::class.java, id,
    )!!

    private fun orderedOutboxEvents(count: Int): List<AnalysisEvent> {
        val base = java.time.Instant.parse("2026-01-01T00:00:00Z")
        return (0 until count).map { index ->
            outboxEvent().copy(createdAt = base.plusSeconds(index.toLong()))
        }
    }

    @Test
    fun outboxEnqueueJoinsBusinessTransactionAndRollsBackWithIt() {
        val id = create("outbox business mutation")
        val committed = outboxEvent().copy(
            snippetId = id,
            sourceRevision = snippets.findByIdWithLanguage(id)!!.sourceRevision,
            configRevision = configs.getFormatSnapshot("owner").revision,
        )
        val rolledBack = outboxEvent().copy(snippetId = id)
        assertFailsWith<org.springframework.transaction.IllegalTransactionStateException> {
            outbox.enqueue(outboxEvent())
        }
        TransactionTemplate(transactionManager).execute {
            jdbc.update("UPDATE snippet SET name='outbox committed' WHERE id=?", id)
            outbox.enqueue(committed)
        }
        assertEquals("PENDING", outboxState(committed.eventId))
        assertEquals("outbox committed", snippets.findByIdWithLanguage(id)?.name)
        assertFailsWith<IllegalStateException> {
            TransactionTemplate(transactionManager).execute {
                jdbc.update("UPDATE snippet SET name='outbox rolled back' WHERE id=?", id)
                outbox.enqueue(rolledBack)
                throw IllegalStateException("rollback")
            }
        }
        assertEquals("outbox committed", snippets.findByIdWithLanguage(id)?.name)
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM analysis_outbox WHERE event_id=?", Int::class.java, rolledBack.eventId))
        Mockito.verifyNoInteractions(publisher)
        allowOwner(id)
        service.deleteSnippet(id, jwt)
        assertEquals("PENDING", outboxState(committed.eventId))
    }

    @Test
    fun outboxValidatesRevisionIdentityAndLegacyMessagesDecode() {
        val event = outboxEvent()
        for (invalid in listOf(
            event.copy(sourceRevision = null),
            event.copy(configRevision = null),
            outboxEvent(AnalysisEventType.TEST_EXECUTION).copy(configRevision = UUID.randomUUID()),
        )) {
            assertFailsWith<org.springframework.dao.InvalidDataAccessApiUsageException> {
                TransactionTemplate(transactionManager).execute { outbox.enqueue(invalid) }
            }
        }
        assertEquals(event, AnalysisEvent.fromFields(event.toFields()))
        val legacy = AnalysisEvent.fromFields(event.toFields() - "sourceRevision" - "configRevision")
        assertNull(legacy.sourceRevision)
        assertNull(legacy.configRevision)
        assertEquals(event.eventId, legacy.eventId)
    }

    @Test
    fun relayPublishesAndDoesNotSelectPublishedEventAgain() {
        val event = outboxEvent()
        TransactionTemplate(transactionManager).execute { outbox.enqueue(event) }
        val sent = mutableListOf<AnalysisEvent>()
        Mockito.doAnswer { call ->
            sent.add(call.getArgument(0))
            RecordId.of("1-0")
        }.`when`(publisher).publish(Mockito.any(AnalysisEvent::class.java) ?: event)
        val relay = AnalysisOutboxRelay(outbox, publisher, 10, 30_000)
        relay.relay()
        assertEquals("PUBLISHED", outboxState(event.eventId))
        assertEquals(listOf(event), sent)
        assertEquals(event, AnalysisEvent.fromFields(sent.single().toFields()))
        relay.relay()
        assertEquals(1, sent.size)
    }

    @Test
    fun relayClaimsOnlyTheEventItIsAboutToPublish() {
        val events = orderedOutboxEvents(3)
        TransactionTemplate(transactionManager).execute { events.forEach(outbox::enqueue) }
        val published = mutableListOf<UUID>()
        Mockito.doAnswer { call ->
            val id = call.getArgument<AnalysisEvent>(0).eventId
            published.add(id)
            assertEquals("CLAIMED", outboxState(id))
            assertEquals(1, jdbc.queryForObject(
                "SELECT count(*) FROM analysis_outbox WHERE state='CLAIMED'", Int::class.java,
            ))
            if (id == events[0].eventId) {
                assertEquals("PENDING", outboxState(events[1].eventId))
                assertEquals("PENDING", outboxState(events[2].eventId))
            }
            if (id == events[1].eventId) {
                assertEquals("PUBLISHED", outboxState(events[0].eventId))
                assertEquals("PENDING", outboxState(events[2].eventId))
            }
            RecordId.of("1-0")
        }.`when`(publisher).publish(Mockito.any(AnalysisEvent::class.java) ?: events[0])
        AnalysisOutboxRelay(outbox, publisher, 3, 30_000).relay()
        assertEquals(events.map { it.eventId }, published)
        assertEquals(events.map { "PUBLISHED" }, events.map { outboxState(it.eventId) })
    }

    @Test
    fun laterEventReceivesFreshLeaseAfterEarlierClaimIsLost() {
        val events = orderedOutboxEvents(2)
        TransactionTemplate(transactionManager).execute { events.forEach(outbox::enqueue) }
        Mockito.doAnswer { call ->
            val id = call.getArgument<AnalysisEvent>(0).eventId
            if (id == events[0].eventId) {
                // Model a slow, failed publication whose claim has already expired.
                jdbc.update("""
                    UPDATE analysis_outbox SET state='PENDING',claim_token=NULL,
                        claim_expires_at=NULL,next_attempt_at=now()+interval '1 hour'
                    WHERE event_id=?
                """.trimIndent(), id)
                throw IllegalStateException("publication response lost")
            }
            assertEquals("CLAIMED", outboxState(id))
            assertEquals(true, jdbc.queryForObject("""
                SELECT claim_expires_at > now() + interval '20 seconds'
                FROM analysis_outbox WHERE event_id=?
            """.trimIndent(), Boolean::class.java, id))
            RecordId.of("1-0")
        }.`when`(publisher).publish(Mockito.any(AnalysisEvent::class.java) ?: events[0])
        AnalysisOutboxRelay(outbox, publisher, 2, 30_000).relay()
        assertEquals("PENDING", outboxState(events[0].eventId))
        assertEquals("PUBLISHED", outboxState(events[1].eventId))
    }

    @Test
    fun relayHonorsConfiguredMaximumAndRequiresAdequateLease() {
        val events = orderedOutboxEvents(3)
        TransactionTemplate(transactionManager).execute { events.forEach(outbox::enqueue) }
        Mockito.doReturn(RecordId.of("1-0")).`when`(publisher)
            .publish(Mockito.any(AnalysisEvent::class.java) ?: events[0])
        assertFailsWith<IllegalArgumentException> { AnalysisOutboxRelay(outbox, publisher, 2, 5_000) }
        val relay = AnalysisOutboxRelay(outbox, publisher, 2, 30_000)
        relay.relay()
        assertEquals("PUBLISHED", outboxState(events[0].eventId))
        assertEquals("PUBLISHED", outboxState(events[1].eventId))
        assertEquals("PENDING", outboxState(events[2].eventId))
        Mockito.verify(publisher, Mockito.times(2)).publish(Mockito.any(AnalysisEvent::class.java) ?: events[0])
        relay.relay()
        assertEquals("PUBLISHED", outboxState(events[2].eventId))
    }

    @Test
    fun failedPublicationRetriesSameEventAndDoesNotBlockAnother() {
        val failing = outboxEvent()
        val succeeding = outboxEvent(AnalysisEventType.TEST_EXECUTION)
        TransactionTemplate(transactionManager).execute {
            outbox.enqueue(failing)
            outbox.enqueue(succeeding)
        }
        val sent = mutableListOf<AnalysisEvent>()
        Mockito.doAnswer { call ->
            val event = call.getArgument<AnalysisEvent>(0)
            sent.add(event)
            if (event.eventId == failing.eventId && sent.count { it.eventId == failing.eventId } == 1)
                throw IllegalStateException("redis unavailable")
            RecordId.of("1-0")
        }.`when`(publisher).publish(Mockito.any(AnalysisEvent::class.java) ?: failing)
        val relay = AnalysisOutboxRelay(outbox, publisher, 10, 30_000)
        relay.relay()
        assertEquals("PENDING", outboxState(failing.eventId))
        assertEquals("PUBLISHED", outboxState(succeeding.eventId))
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM analysis_outbox WHERE event_id=?", Int::class.java, failing.eventId))
        jdbc.update("UPDATE analysis_outbox SET next_attempt_at=now() WHERE event_id=?", failing.eventId)
        relay.relay()
        assertEquals("PUBLISHED", outboxState(failing.eventId))
        assertEquals(listOf(failing, failing), sent.filter { it.eventId == failing.eventId })
    }

    @Test
    fun expiredClaimRecoversAndOldWorkerCannotFinalizeNewClaim() {
        val event = outboxEvent()
        TransactionTemplate(transactionManager).execute { outbox.enqueue(event) }
        val first = outbox.claim(1, 30_000).single()
        assertEquals(emptyList(), outbox.claim(1, 30_000))
        jdbc.update("UPDATE analysis_outbox SET claim_expires_at=now()-interval '1 second' WHERE event_id=?", event.eventId)
        val second = outbox.claim(1, 30_000).single()
        assertNotEquals(first.claimToken, second.claimToken)
        assertEquals(first.event, second.event)
        assertEquals(false, outbox.markPublished(first))
        assertEquals(false, outbox.fail(first, IllegalStateException("obsolete")))
        assertEquals("CLAIMED", outboxState(event.eventId))
        assertEquals(true, outbox.markPublished(second))
        assertEquals(false, outbox.markPublished(first))
        assertEquals("PUBLISHED", outboxState(event.eventId))
    }

    @Test
    fun concurrentRelaysCannotClaimTheSameEventAndAmbiguousPublishKeepsItsId() {
        val event = outboxEvent()
        TransactionTemplate(transactionManager).execute { outbox.enqueue(event) }
        val claims = race { outbox.claim(1, 30_000) }
        assertEquals(1, claims.flatten().size)
        val first = claims.flatten().single()
        val publishedPayload = first.event.toFields() // Simulate Redis accepting before local finalization.
        jdbc.update("UPDATE analysis_outbox SET claim_expires_at=now()-interval '1 second' WHERE event_id=?", event.eventId)
        val retry = outbox.claim(1, 30_000).single()
        assertEquals(publishedPayload, retry.event.toFields())
        assertEquals(true, outbox.markPublished(retry))
    }

    // V13C.3B: real PostgreSQL transactions; no mocked persistence or repositories.
    @Autowired
    lateinit var progressivePersistence: com.snippetsearcher.snippet.service.ProgressiveTestExecutionService

    private fun withProgressivePersistenceFixture(
        action: (com.snippetsearcher.snippet.service.PreparedProgressiveTest) -> Unit,
    ) {
        val snippetId = UUID.randomUUID()
        val revision = UUID.randomUUID()
        val content = "println(5);"
        try {
            // Seed only the source metadata and its active ownership. The test definition
            // itself is created by the actual transactional TestPersistenceService.
            TransactionTemplate(transactionManager).execute {
                assertEquals(1, jdbc.update("""
                    INSERT INTO snippet (id, name, code_url, source_revision, language_id, version, created_at, updated_at)
                    SELECT ?, 'progressive persistence fixture', ?, ?, id, '1.1', now(), now()
                    FROM language WHERE name = 'PrintScript'
                """.trimIndent(), snippetId, "/v1/asset/snippets/$revision.ps", revision))
                assertEquals(1, jdbc.update("""
                    INSERT INTO snippet_ownership_lifecycle (snippet_id, owner_id, state)
                    VALUES (?, 'owner', 'ACTIVE')
                """.trimIndent(), snippetId))
            }
            val definition = testPersistence.createTest(
                snippetId, TestCreateRequest("Addition", listOf("2", "3"), listOf("2", "5")),
            )
            val prepared = com.snippetsearcher.snippet.service.PreparedProgressiveTest(
                snippetId,
                com.snippetsearcher.snippet.service.InteractiveSource(content, "1.1", revision, "owner"),
                definition,
            )
            action(prepared)
        } finally {
            // Scoped cleanup, in FK-safe order. The database belongs to Testcontainers.
            TransactionTemplate(transactionManager).execute {
                jdbc.update("DELETE FROM log WHERE snippet_id=? OR test_id IN (SELECT id FROM test WHERE snippet_id=?)", snippetId, snippetId)
                jdbc.update("DELETE FROM test WHERE snippet_id=?", snippetId)
                jdbc.update("DELETE FROM snippet WHERE id=?", snippetId)
                jdbc.update("DELETE FROM snippet_ownership_lifecycle WHERE snippet_id=?", snippetId)
            }
        }
    }

    private fun progressiveExecution(outputs: List<String> = listOf("2", "5")) =
        com.snippetsearcher.snippet.dto.validation.ExecutionResponse(true, outputs, emptyList())

    private fun progressiveLogIds(
        prepared: com.snippetsearcher.snippet.service.PreparedProgressiveTest
    ): List<UUID> =
        jdbc.queryForList(
            "SELECT id FROM log WHERE snippet_id=? OR test_id=?",
            UUID::class.java,
            prepared.snippetId,
            prepared.test.id
        ).map { requireNotNull(it) }

    private fun assertProgressiveLog(
        prepared: com.snippetsearcher.snippet.service.PreparedProgressiveTest,
        outputs: List<String>,
        expectedStatus: String,
        expectedActualJson: String,
    ) {
        assertEquals(emptyList(), progressiveLogIds(prepared))
        val result = progressivePersistence.complete(prepared, progressiveExecution(outputs), 42L)
        assertEquals(expectedStatus, result.status)
        assertEquals(prepared.test.id, result.testId)
        assertEquals(outputs, result.actualOutput)
        assertEquals(prepared.test.output, result.expectedOutput)
        assertEquals(42L, result.durationMs)
        assertEquals(listOf(result.logId), progressiveLogIds(prepared))
        // Read committed data directly, outside the service transaction.
        assertEquals(1, jdbc.queryForObject("""
            SELECT count(*) FROM log l JOIN tag t ON t.id=l.tag_id
            WHERE l.id=? AND l.snippet_id=? AND l.test_id=? AND t.name='test_execution'
        """.trimIndent(), Int::class.java, result.logId, prepared.snippetId, prepared.test.id))
        val data = jdbc.query("SELECT name, data FROM data WHERE log_id=?",
            { row, _ -> row.getString(1) to row.getString(2) }, result.logId)
        assertEquals(4, data.size)
        assertEquals(mapOf(
            "status" to expectedStatus,
            "actual_output" to expectedActualJson,
            "expected_output" to "[\"2\",\"5\"]",
            "duration_ms" to "42",
        ), data.toMap())
    }

    private fun assertProgressiveRejected(
        prepared: com.snippetsearcher.snippet.service.PreparedProgressiveTest,
        status: HttpStatus,
        reason: String,
    ) {
        assertEquals(emptyList(), progressiveLogIds(prepared))
        val error = assertFailsWith<ResponseStatusException> {
            progressivePersistence.complete(prepared, progressiveExecution(), 42L)
        }
        assertEquals(status, error.statusCode)
        assertEquals(reason, error.reason)
        assertEquals(emptyList(), progressiveLogIds(prepared))
    }

    @Test
    fun progressivePersistenceCommitsPassingResultAndLogData() {
        withProgressivePersistenceFixture { prepared ->
            assertProgressiveLog(prepared, listOf("2", "5"), "passed", "[\"2\",\"5\"]")
        }
    }

    @Test
    fun progressivePersistenceCommitsFailingResultAndLogData() {
        withProgressivePersistenceFixture { prepared ->
            assertProgressiveLog(prepared, listOf("2", "6"), "failed", "[\"2\",\"6\"]")
        }
    }

    @Test
    fun progressivePersistenceRejectsReplacedSource() {
        withProgressivePersistenceFixture { prepared ->
            val nextRevision = UUID.randomUUID()
            snippetPersistence.replaceSource(prepared.snippetId, prepared.source.revision,
                nextRevision, "/v1/asset/snippets/$nextRevision.ps")
            assertEquals(nextRevision, snippets.findByIdWithLanguage(prepared.snippetId)!!.sourceRevision)
            assertProgressiveRejected(prepared, HttpStatus.CONFLICT, "Snippet source changed during test execution")
        }
    }

    @Test
    fun progressivePersistenceRejectsChangedInputs() {
        withProgressivePersistenceFixture { prepared ->
            val changed = testPersistence.updateTest(prepared.snippetId, prepared.test.id,
                TestCreateRequest(prepared.test.name, listOf("3", "2"), prepared.test.output))
            assertEquals(listOf("3", "2"), changed.input)
            assertProgressiveRejected(prepared, HttpStatus.CONFLICT, "Test changed during execution")
        }
    }

    @Test
    fun progressivePersistenceRejectsChangedExpectedOutputs() {
        withProgressivePersistenceFixture { prepared ->
            val changed = testPersistence.updateTest(prepared.snippetId, prepared.test.id,
                TestCreateRequest(prepared.test.name, prepared.test.input, listOf("5", "2")))
            assertEquals(listOf("5", "2"), changed.output)
            assertProgressiveRejected(prepared, HttpStatus.CONFLICT, "Test changed during execution")
        }
    }

    @Test
    fun progressivePersistenceRejectsRenamedTest() {
        withProgressivePersistenceFixture { prepared ->
            val changed = testPersistence.updateTest(prepared.snippetId, prepared.test.id,
                TestCreateRequest("Renamed", prepared.test.input, prepared.test.output))
            assertEquals("Renamed", changed.name)
            assertProgressiveRejected(prepared, HttpStatus.CONFLICT, "Test changed during execution")
        }
    }

    @Test
    fun progressivePersistenceRejectsDeletedTest() {
        withProgressivePersistenceFixture { prepared ->
            testPersistence.deleteTest(prepared.snippetId, prepared.test.id)
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM test WHERE id=?", Int::class.java, prepared.test.id))
            assertProgressiveRejected(prepared, HttpStatus.NOT_FOUND, "Test not found")
        }
    }

    @Test
    fun progressivePersistenceRejectsDeletedSnippet() {
        withProgressivePersistenceFixture { prepared ->
            snippetPersistence.deleteSnippetMetadata(prepared.snippetId, prepared.source.revision)
            assertNull(snippets.findByIdWithLanguage(prepared.snippetId))
            assertEquals("PENDING_DELETION", lifecycle.get(prepared.snippetId)?.state)
            assertProgressiveRejected(prepared, HttpStatus.NOT_FOUND, "Snippet unavailable")
        }
    }

    private fun <T> race(action: (Int) -> T): List<T> {
        val start = CyclicBarrier(2)
        return Executors.newFixedThreadPool(2).use { pool ->
            (0..1).map { index -> pool.submit<T> {
                start.await(5, TimeUnit.SECONDS)
                action(index)
            } }.map { it.get(10, TimeUnit.SECONDS) }
        }
    }

    private fun allowOwner(id: UUID) {
        Mockito.`when`(auth.getPermission(id, jwt))
            .thenReturn(PermissionCheckResponse(id, "owner", "OWNER", true, true, true))
    }

    companion object {
        private val legacyId = UUID.randomUUID()
        private val unresolvedId = UUID.randomUUID()

        @Container @JvmField
        val postgres = PostgreSQLContainer("postgres:16.6-alpine")

        @DynamicPropertySource @JvmStatic
        fun database(registry: DynamicPropertyRegistry) {
            val url = postgres.jdbcUrl
            Flyway.configure().dataSource(url, postgres.username, postgres.password)
                .target("4").load().migrate()
            DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
                connection.prepareStatement("""
                    INSERT INTO snippet (id, name, code_url, language_id, version, created_at, updated_at)
                    SELECT ?, 'legacy', ?, id, '1.0', now(), now() FROM language WHERE name = 'PrintScript'
                """.trimIndent()).use { statement ->
                    statement.setObject(1, legacyId)
                    statement.setString(2, "/v1/asset/snippets/$legacyId.ps")
                    assertEquals(1, statement.executeUpdate())
                    statement.setObject(1, unresolvedId)
                    statement.setString(2, "/v1/asset/snippets/$unresolvedId.ps")
                    assertEquals(1, statement.executeUpdate())
                }
            }
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }


}
