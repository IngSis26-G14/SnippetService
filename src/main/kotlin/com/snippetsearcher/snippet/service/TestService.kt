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
    private val lifecycle: OwnershipLifecycle,
    private val snippetExecutionService: SnippetExecutionService,
) {

    fun createTest(
        snippetId: UUID,
        request: TestCreateRequest,
        jwt: Jwt,
    ): TestResponseDto {

        requireAccess(snippetId, jwt, write = true)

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
            snippetId,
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

        requireAccess(snippetId, jwt, write = true)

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

        requireAccess(snippetId, jwt, write = true)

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

        // 1. Verify access.

        requireAccess(snippetId, jwt)

        // 2. Capture the test definition.

        val test = testPersistenceService.getTest(
            snippetId,
            testId,
        )

        // 3. Execute and capture the actual source revision.

        val startTime = System.nanoTime()

        val revisionedExecution =
            snippetExecutionService.executeWithRevision(
                snippetId = snippetId,
                inputs = test.input,
                jwt = jwt,
            )

        val execution = revisionedExecution.response

        val durationMs = TimeUnit.NANOSECONDS.toMillis(
            System.nanoTime() - startTime,
        )

        // 4. Determine whether the test passed.

        val passed =
            execution.success &&
                    execution.output == test.output

        // 5. Persist only if the source and test still match.

        val logId = testPersistenceService.recordExecution(
            snippetId = snippetId,
            testId = testId,
            expectedSourceRevision =
                revisionedExecution.sourceRevision,
            executedTest = test,
            execution = execution,
            passed = passed,
            durationMs = durationMs,
        )

        // 6. Preserve the existing HTTP response.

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

        val permission = authServiceClient.getPermission(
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
                "Insufficient snippet permissions",
            )
        }

        if (!snippetRepository.existsById(snippetId)) {

            throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found",
            )
        }
    }
}