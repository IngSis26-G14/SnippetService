
package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.service.InteractiveExecutionGatewayService
import com.snippetsearcher.snippet.service.InteractiveSource
import com.snippetsearcher.snippet.service.PreparedProgressiveTest
import com.snippetsearcher.snippet.service.ProgressiveTestExecutionService
import com.snippetsearcher.snippet.service.TestPersistenceService
import com.snippetsearcher.snippet.service.TestService
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProgressiveTestExecutionServiceTest {

    private val gateway =
        Mockito.mock(InteractiveExecutionGatewayService::class.java)

    private val tests =
        Mockito.mock(TestService::class.java)

    private val persistence =
        Mockito.mock(TestPersistenceService::class.java)

    private val service = ProgressiveTestExecutionService(
        gateway,
        tests,
        persistence,
    )

    private val snippetId = UUID.randomUUID()
    private val testId = UUID.randomUUID()
    private val revision = UUID.randomUUID()
    private val logId = UUID.randomUUID()

    private val source = InteractiveSource(
        content = "println(5);",
        version = "1.1",
        revision = revision,
        userId = "owner",
    )

    private val definition = TestResponseDto(
        id = testId,
        name = "Addition",
        input = listOf("2", "3"),
        output = listOf("2", "5"),
    )

    private val prepared = PreparedProgressiveTest(
        snippetId = snippetId,
        source = source,
        test = definition,
    )

    private fun jwt(
        expiry: Instant = Instant.now().plusSeconds(60),
    ): Jwt = Jwt.withTokenValue("test-token")
        .header("alg", "none")
        .subject("owner")
        .expiresAt(expiry)
        .build()

    @Test
    fun `prepare captures authorized source and test definition`() {
        val jwt = jwt()
        val connected: () -> Boolean = { true }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenReturn(jwt to source)

        Mockito.`when`(
            tests.getTest(snippetId, testId, jwt),
        ).thenReturn(definition)

        val (actualJwt, result) = service.prepare(
            "test-token",
            snippetId,
            testId,
            connected,
        )

        assertSame(jwt, actualJwt)
        assertEquals(prepared, result)

        Mockito.verify(tests).getTest(
            snippetId, testId, jwt,
        )

        Mockito.verifyNoInteractions(persistence)
    }

    @Test
    fun `denied authorization prevents loading the test`() {
        val connected: () -> Boolean = { true }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenThrow(
            ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "READ permission required",
            ),
        )

        val error = assertFailsWith<ResponseStatusException> {
            service.prepare(
                "test-token", snippetId, testId, connected,
            )
        }

        assertEquals(403, error.statusCode.value())

        Mockito.verifyNoInteractions(tests, persistence)
    }

    @Test
    fun `missing test prevents execution preparation`() {
        val jwt = jwt()
        val connected: () -> Boolean = { true }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenReturn(jwt to source)

        Mockito.`when`(
            tests.getTest(snippetId, testId, jwt),
        ).thenThrow(
            ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Test not found",
            ),
        )

        val error = assertFailsWith<ResponseStatusException> {
            service.prepare(
                "test-token", snippetId, testId, connected,
            )
        }

        assertEquals(404, error.statusCode.value())

        Mockito.verifyNoInteractions(persistence)
    }

    @Test
    fun `disconnection prevents loading test definition`() {
        val jwt = jwt()
        val connected: () -> Boolean = { false }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenReturn(jwt to source)

        assertFailsWith<IllegalStateException> {
            service.prepare(
                "test-token", snippetId, testId, connected,
            )
        }

        Mockito.verifyNoInteractions(tests, persistence)
    }

    @Test
    fun `expired token prevents loading test definition`() {
        val jwt = jwt(Instant.now().minusSeconds(1))
        val connected: () -> Boolean = { true }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenReturn(jwt to source)

        assertFailsWith<IllegalArgumentException> {
            service.prepare(
                "test-token", snippetId, testId, connected,
            )
        }

        Mockito.verifyNoInteractions(tests, persistence)
    }

    @Test
    fun `disconnection during test loading prevents preparation`() {
        val jwt = jwt()
        var live = true
        val connected: () -> Boolean = { live }

        Mockito.`when`(
            gateway.authorizeAndLoad(
                "test-token", snippetId, connected,
            ),
        ).thenReturn(jwt to source)

        Mockito.`when`(
            tests.getTest(snippetId, testId, jwt),
        ).thenAnswer {
            live = false
            definition
        }

        assertFailsWith<IllegalStateException> {
            service.prepare(
                "test-token", snippetId, testId, connected,
            )
        }

        assertFalse(live)
        Mockito.verifyNoInteractions(persistence)
    }

    @Test
    fun `successful execution with matching outputs passes`() {
        val execution = ExecutionResponse(
            success = true,
            output = listOf("2", "5"),
            errors = emptyList(),
        )

        expectPersistence(execution, true)

        val result = service.complete(
            prepared, execution, 20L,
        )

        assertEquals("passed", result.status)
        assertEquals(testId, result.testId)
        assertEquals(logId, result.logId)
        assertEquals(definition.output, result.actualOutput)
        assertEquals(definition.output, result.expectedOutput)
        assertEquals(20L, result.durationMs)
        assertTrue(result.errors.isEmpty())

        verifyPersistence(execution, true)
    }

    @Test
    fun `different outputs fail the test`() {
        val execution = ExecutionResponse(
            success = true,
            output = listOf("2", "6"),
            errors = emptyList(),
        )

        expectPersistence(execution, false)

        val result = service.complete(
            prepared, execution, 20L,
        )

        assertEquals("failed", result.status)
        assertEquals(listOf("2", "6"), result.actualOutput)

        verifyPersistence(execution, false)
    }

    @Test
    fun `matching outputs in different order fail the test`() {
        val execution = ExecutionResponse(
            success = true,
            output = listOf("5", "2"),
            errors = emptyList(),
        )

        expectPersistence(execution, false)

        val result = service.complete(
            prepared, execution, 20L,
        )

        assertEquals("failed", result.status)

        verifyPersistence(execution, false)
    }

    @Test
    fun `failed execution cannot pass even with matching output`() {
        val execution = ExecutionResponse(
            success = false,
            output = definition.output,
            errors = emptyList(),
        )

        expectPersistence(execution, false)

        val result = service.complete(
            prepared, execution, 20L,
        )

        assertEquals("failed", result.status)

        verifyPersistence(execution, false)
    }

    @Test
    fun `stale revision conflict propagates without a successful result`() {
        val execution = ExecutionResponse(
            success = true,
            output = definition.output,
            errors = emptyList(),
        )

        Mockito.`when`(
            persistence.recordExecution(
                snippetId,
                testId,
                revision,
                definition,
                execution,
                true,
                20L,
            ),
        ).thenThrow(
            ResponseStatusException(
                HttpStatus.CONFLICT,
                "Snippet source changed during execution",
            ),
        )

        val error = assertFailsWith<ResponseStatusException> {
            service.complete(prepared, execution, 20L)
        }

        assertEquals(409, error.statusCode.value())

        verifyPersistence(execution, true)
    }

    @Test
    fun `negative duration is rejected before persistence`() {
        val execution = ExecutionResponse(
            success = true,
            output = definition.output,
            errors = emptyList(),
        )

        assertFailsWith<IllegalArgumentException> {
            service.complete(prepared, execution, -1L)
        }

        Mockito.verifyNoInteractions(persistence)
    }

    private fun expectPersistence(
        execution: ExecutionResponse,
        passed: Boolean,
    ) {
        Mockito.`when`(
            persistence.recordExecution(
                snippetId,
                testId,
                revision,
                definition,
                execution,
                passed,
                20L,
            ),
        ).thenReturn(logId)
    }

    private fun verifyPersistence(
        execution: ExecutionResponse,
        passed: Boolean,
    ) {
        Mockito.verify(persistence).recordExecution(
            snippetId,
            testId,
            revision,
            definition,
            execution,
            passed,
            20L,
        )

        Mockito.verifyNoMoreInteractions(persistence)
    }
}
