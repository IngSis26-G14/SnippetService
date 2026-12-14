
package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.tests.TestRunResponse
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

data class PreparedProgressiveTest(
    val snippetId: UUID,
    val source: InteractiveSource,
    val test: TestResponseDto,
)

@Service
class ProgressiveTestExecutionService(
    private val gateway: InteractiveExecutionGatewayService,
    private val tests: TestService,
    private val persistence: TestPersistenceService,
) {

    fun prepare(
        accessToken: String,
        snippetId: UUID,
        testId: UUID,
        stillConnected: () -> Boolean,
    ): Pair<Jwt, PreparedProgressiveTest> {

        val (jwt, source) = gateway.authorizeAndLoad(
            accessToken = accessToken,
            snippetId = snippetId,
            stillConnected = stillConnected,
        )

        requireLiveRequest(jwt, stillConnected)

        val test = tests.getTest(
            snippetId = snippetId,
            testId = testId,
            jwt = jwt,
        )

        requireLiveRequest(jwt, stillConnected)

        return jwt to PreparedProgressiveTest(
            snippetId = snippetId,
            source = source,
            test = test.copy(
                input = test.input.toList(),
                output = test.output.toList(),
            ),
        )
    }

    fun complete(
        prepared: PreparedProgressiveTest,
        execution: ExecutionResponse,
        durationMs: Long,
    ): TestRunResponse {

        require(durationMs >= 0) {
            "Execution duration cannot be negative"
        }

        val passed =
            execution.success &&
                    execution.output == prepared.test.output

        val logId = persistence.recordExecution(
            snippetId = prepared.snippetId,
            testId = prepared.test.id,
            expectedSourceRevision = prepared.source.revision,
            executedTest = prepared.test,
            execution = execution,
            passed = passed,
            durationMs = durationMs,
        )

        return TestRunResponse(
            testId = prepared.test.id,
            status = if (passed) "passed" else "failed",
            actualOutput = execution.output.toList(),
            expectedOutput = prepared.test.output.toList(),
            errors = execution.errors.toList(),
            durationMs = durationMs,
            logId = logId,
        )
    }

    private fun requireLiveRequest(
        jwt: Jwt,
        stillConnected: () -> Boolean,
    ) {
        check(stillConnected()) {
            "Browser disconnected"
        }

        val expiry = requireNotNull(jwt.expiresAt) {
            "Missing token expiration"
        }

        require(expiry.isAfter(Instant.now())) {
            "Authentication expired"
        }
    }
}
