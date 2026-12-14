package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.messaging.AnalysisProcessingRepository
import com.snippetsearcher.snippet.messaging.EffectiveRevisions
import com.snippetsearcher.snippet.messaging.ProcessingClaim
import com.snippetsearcher.snippet.messaging.TerminalProcessingState
import com.snippetsearcher.snippet.models.Test
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.repository.TestRepository
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper
import java.util.UUID

@Service
class TestPersistenceService(
    private val testRepository: TestRepository,
    private val snippetRepository: SnippetRepository,
    private val lifecycle: OwnershipLifecycle,
    private val jdbcTemplate: JdbcTemplate,
    private val logService: LogService,
    private val objectMapper: ObjectMapper,
    private val processing: AnalysisProcessingRepository,
) {

    @Transactional
    fun createTest(
        snippetId: UUID,
        request: TestCreateRequest,
    ): TestResponseDto {

        lifecycle.lockActive(snippetId)

        val snippet = snippetRepository
            .findById(snippetId)
            .orElseThrow {
                ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Snippet not found",
                )
            }

        val test = Test(
            id = UUID.randomUUID(),
            snippet = snippet,
            name = request.name.trim(),
            input = request.input.toList(),
            output = request.output.toList(),
        )

        return testRepository
            .save(test)
            .toResponse()
    }

    @Transactional(readOnly = true)
    fun listTests(
        snippetId: UUID,
    ): List<TestResponseDto> {

        return testRepository
            .findBySnippetId(snippetId)
            .map { it.toResponse() }
    }

    @Transactional(readOnly = true)
    fun getTest(
        snippetId: UUID,
        testId: UUID,
    ): TestResponseDto {

        return findTest(
            snippetId,
            testId,
        ).toResponse()
    }

    @Transactional
    fun updateTest(
        snippetId: UUID,
        testId: UUID,
        request: TestCreateRequest,
    ): TestResponseDto {

        lifecycle.lockActive(snippetId)

        val test = findTest(snippetId, testId)

        test.name = request.name.trim()
        test.input = request.input.toList()
        test.output = request.output.toList()

        return test.toResponse()
    }

    @Transactional
    fun deleteTest(
        snippetId: UUID,
        testId: UUID,
    ) {

        lifecycle.lockActive(snippetId)

        val test = findTest(snippetId, testId)

        jdbcTemplate.update(
            "DELETE FROM log WHERE test_id = ?",
            test.id,
        )

        testRepository.delete(test)
        testRepository.flush()
    }

    // Manual test execution persistence.

    @Transactional
    fun recordExecution(
        snippetId: UUID,
        testId: UUID,
        expectedSourceRevision: UUID,
        executedTest: TestResponseDto,
        execution: ExecutionResponse,
        passed: Boolean,
        durationMs: Long,
    ): UUID {

        lifecycle.lockActive(snippetId)

        requireSourceRevision(
            snippetId,
            expectedSourceRevision,
        )

        val test = findTest(snippetId, testId)

        requireUnchangedTest(
            test,
            executedTest,
        )

        return persistExecutionLog(
            test = test,
            execution = execution,
            expected = executedTest,
            passed = passed,
            durationMs = durationMs,
        )
    }

    // Atomic batch persistence for the existing background path.

    @Transactional
    fun recordBatch(
        batch: ComputedTestBatch,
    ) {

        lifecycle.lockActive(batch.snippetId)

        requireSourceRevision(
            batch.snippetId,
            batch.sourceRevision,
        )

        persistBatchResults(batch)
    }

    // V9: persist all test results and complete the event
    // within the same PostgreSQL transaction.

    @Transactional
    fun completeBackgroundExecution(
        claim: ProcessingClaim,
        ownerId: String,
        batch: ComputedTestBatch,
    ) {

        // 1. Verify and lock the current processing claim.

        processing.requireValidClaim(claim)

        // 2. Verify pinned revision identities.

        val expected = EffectiveRevisions(
            ownerId = ownerId,
            sourceRevision = batch.sourceRevision,
            configRevision = null,
        )

        val pinned = processing.pinRevisions(
            claim,
            expected,
        )

        check(pinned == expected) {
            "Test batch does not match event revisions"
        }

        // 3. Verify the trusted owner and lifecycle.

        val durableOwner = lifecycle.lockActive(
            batch.snippetId,
        )

        if (durableOwner != ownerId) {

            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Snippet owner changed during execution",
            )
        }

        // 4. Verify the source revision.

        requireSourceRevision(
            batch.snippetId,
            batch.sourceRevision,
        )

        // 5. Verify and persist the entire batch.

        persistBatchResults(batch)

        // 6. Complete the event atomically.

        processing.complete(
            claim,
            TerminalProcessingState.COMPLETED,
        )
    }

    // Verify that the snippet still has the executed revision.
    // The caller must already hold the lifecycle lock.

    private fun requireSourceRevision(
        snippetId: UUID,
        expectedRevision: UUID,
    ) {

        snippetRepository.lockSourceRevision(
            snippetId,
            expectedRevision,
        ) ?: throw ResponseStatusException(
            HttpStatus.CONFLICT,
            "Snippet source changed during test execution",
        )
    }

    // Validate the complete test set before writing results.

    private fun persistBatchResults(
        batch: ComputedTestBatch,
    ) {

        val currentTests = testRepository
            .findBySnippetId(batch.snippetId)
            .associateBy { it.id }

        val executedTests = batch.results
            .associateBy { it.test.id }

        check(executedTests.size == batch.results.size) {
            "Duplicate test results in background batch"
        }

        if (currentTests.keys != executedTests.keys) {

            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Test set changed during execution",
            )
        }

        // Verify every definition before persisting any log.

        batch.results.forEach { result ->

            val current = currentTests.getValue(
                result.test.id,
            )

            requireUnchangedTest(
                current,
                result.test,
            )
        }

        // Persist all results inside the caller's transaction.

        batch.results.forEach { result ->

            val current = currentTests.getValue(
                result.test.id,
            )

            persistExecutionLog(
                test = current,
                execution = result.execution,
                expected = result.test,
                passed = result.passed,
                durationMs = result.durationMs,
            )
        }
    }

    // Verify that the test definition has not changed.

    private fun requireUnchangedTest(
        current: Test,
        executed: TestResponseDto,
    ) {

        if (
            current.id != executed.id ||
            current.name != executed.name ||
            current.input != executed.input ||
            current.output != executed.output
        ) {

            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Test changed during execution",
            )
        }
    }

    // Shared execution log persistence.

    private fun persistExecutionLog(
        test: Test,
        execution: ExecutionResponse,
        expected: TestResponseDto,
        passed: Boolean,
        durationMs: Long,
    ): UUID {

        val log = logService.logTestExecution(
            test = test,
            actualOutput = objectMapper.writeValueAsString(
                execution.output,
            ),
            expectedOutput = objectMapper.writeValueAsString(
                expected.output,
            ),
            passed = passed,
            durationMs = durationMs,
        )

        return log.id
    }

    private fun findTest(
        snippetId: UUID,
        testId: UUID,
    ): Test {

        return testRepository
            .findByIdAndSnippetId(
                testId,
                snippetId,
            )
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Test not found",
            )
    }

    private fun Test.toResponse(): TestResponseDto {

        return TestResponseDto(
            id = id,
            name = name,
            input = input.toList(),
            output = output.toList(),
        )
    }
}