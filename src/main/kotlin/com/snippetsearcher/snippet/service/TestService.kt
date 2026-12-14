package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.tests.TestRunResponse
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import java.util.concurrent.TimeUnit

@Service
class TestService(
    private val authServiceClient: AuthServiceClient,
    private val snippetRepository: SnippetRepository,
    private val testPersistenceService: TestPersistenceService,
    private val lifecycle: com.snippetsearcher.snippet.service.OwnershipLifecycle,
    private val snippetExecutionService: SnippetExecutionService,
) {

    fun createTest(
        snippetId: UUID,
        request: TestCreateRequest,
        jwt: Jwt,
    ): TestResponseDto {

        requireAccess(
            snippetId,
            jwt,
            write = true,
        )

        return testPersistenceService.createTest(
            snippetId,
            request,
        )
    }

    fun listTests(
        snippetId: UUID,
        jwt: Jwt,
    ): List<TestResponseDto> {

        requireAccess(snippetId, jwt)

        return testPersistenceService.listTests(
            snippetId
        )
    }

    fun getTest(
        snippetId: UUID,
        testId: UUID,
        jwt: Jwt,
    ): TestResponseDto {

        requireAccess(snippetId, jwt)

        return testPersistenceService.getTest(
            snippetId,
            testId,
        )
    }

    fun updateTest(
        snippetId: UUID,
        testId: UUID,
        request: TestCreateRequest,
        jwt: Jwt,
    ): TestResponseDto {

        requireAccess(
            snippetId,
            jwt,
            write = true,
        )

        return testPersistenceService.updateTest(
            snippetId,
            testId,
            request,
        )
    }

    fun deleteTest(
        snippetId: UUID,
        testId: UUID,
        jwt: Jwt,
    ) {

        requireAccess(
            snippetId,
            jwt,
            write = true,
        )

        testPersistenceService.deleteTest(
            snippetId,
            testId,
        )
    }

    fun executeTest(
        snippetId: UUID,
        testId: UUID,
        jwt: Jwt,
    ): TestRunResponse {

        // 1. Verify permission
        requireAccess(snippetId, jwt)

        // 2. Retrieve a snapshot of the test definition
        val test = testPersistenceService.getTest(
            snippetId,
            testId,
        )

        // 3. Start measuring execution duration
        val startTime = System.nanoTime()

        // 4. Execute the existing snippet
        val execution =
            snippetExecutionService.executeSnippet(
                snippetId = snippetId,
                inputs = test.input,
                jwt = jwt,
            )

        // 5. Calculate duration
        val durationMs =
            TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - startTime
            )

        // 6. Determine whether the test passed
        val passed =
            execution.success &&
                    execution.output == test.output

        // 7. Persist the execution result
        val logId =
            testPersistenceService.recordExecution(
                snippetId = snippetId,
                testId = testId,
                executedTest = test,
                execution = execution,
                passed = passed,
                durationMs = durationMs,
            )

        // 8. Return the result
        return TestRunResponse(
            testId = testId,
            status = if (passed) "passed" else "failed",
            actualOutput = execution.output,
            expectedOutput = test.output,
            errors = execution.errors,
            durationMs = durationMs,
            logId = logId,
        )
    }

    private fun requireAccess(
        snippetId: UUID,
        jwt: Jwt,
        write: Boolean = false,
    ) {

        lifecycle.requireActive(snippetId)
        val permission =
            authServiceClient.getPermission(
                snippetId,
                jwt,
            )

        val allowed = if (write) {
            permission.canWrite
        } else {
            permission.canRead
        }

        if (!allowed) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Insufficient snippet permissions"
            )
        }

        if (!snippetRepository.existsById(snippetId)) {
            throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )
        }
    }
}