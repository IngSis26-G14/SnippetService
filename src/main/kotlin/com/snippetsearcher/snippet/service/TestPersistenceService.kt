package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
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
                    "Snippet not found"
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

        return findTest(snippetId, testId)
            .toResponse()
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

        // Remove execution logs before deleting the test.
        jdbcTemplate.update(
            "DELETE FROM log WHERE test_id = ?",
            test.id,
        )

        testRepository.delete(test)
        testRepository.flush()
    }

    @Transactional
    fun recordExecution(
        snippetId: UUID,
        testId: UUID,
        executedTest: TestResponseDto,
        execution: ExecutionResponse,
        passed: Boolean,
        durationMs: Long,
    ): UUID {
        lifecycle.lockActive(snippetId)

        val test = findTest(snippetId, testId)

        if (
            test.name != executedTest.name ||
            test.input != executedTest.input ||
            test.output != executedTest.output
        ) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Test changed during execution"
            )
        }

        val log = logService.logTestExecution(
            test = test,
            actualOutput = objectMapper.writeValueAsString(
                execution.output
            ),
            expectedOutput = objectMapper.writeValueAsString(
                executedTest.output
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
            .findByIdAndSnippetId(testId, snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Test not found"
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
