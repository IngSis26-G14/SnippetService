package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisPersistenceService
import com.snippetsearcher.snippet.service.LogService
import com.snippetsearcher.snippet.service.SnippetAnalysisService
import com.snippetsearcher.snippet.service.SnippetService
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import com.snippetsearcher.snippet.service.AnalysisConfigService
import com.snippetsearcher.snippet.dto.rules.AnalysisConfigRequest
import tools.jackson.databind.node.JsonNodeFactory
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation

@Testcontainers
@SpringBootTest(properties = [
    "spring.config.import=",
    "app.redis.consumer.enabled=false",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://issuer.invalid/",
    "spring.security.oauth2.resourceserver.jwt.audiences=test",
    "auth0.claims-namespace=test",
    "services.asset.base-url=http://localhost.invalid",
    "services.auth.base-url=http://localhost.invalid",
    "services.printscript.base-url=http://localhost.invalid",
    "services.api-key=test-only",
])
class SnippetServiceApplicationTests {
    @Autowired lateinit var snippets: SnippetRepository
    @Autowired lateinit var downloads: SnippetAnalysisService
    @Autowired lateinit var service: SnippetService
    @Autowired lateinit var analysis: AnalysisPersistenceService
    @Autowired lateinit var logs: LogService
    @Autowired lateinit var configs: AnalysisConfigService
    @MockitoBean lateinit var auth: AuthServiceClient
    @MockitoBean lateinit var engine: PrintScriptServiceClient
    @MockitoSpyBean lateinit var assets: AssetServiceClient

    private val jwt = Jwt.withTokenValue("test").header("alg", "test").subject("owner").build()

    @Test
    fun migratedSnippetDownloadsItsLegacyAsset() {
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
        Mockito.verify(auth).registerSnippet(id, jwt)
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

    private fun allowOwner(id: UUID) {
        Mockito.`when`(auth.getPermission(id, jwt))
            .thenReturn(PermissionCheckResponse(id, "owner", "OWNER", true, true, true))
    }

    companion object {
        private val legacyId = UUID.randomUUID()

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
                }
            }
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }


}
