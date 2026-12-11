package com.snippetsearcher.snippet.controller

import com.snippetsearcher.snippet.dto.TestCreateRequest
import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.tests.TestRunResponse
import com.snippetsearcher.snippet.service.TestService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/snippets/{snippetId}/tests")
class TestController(
    private val testService: TestService,
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun createTest(
        @PathVariable snippetId: UUID,

        @Valid @RequestBody request: TestCreateRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): TestResponseDto {

        return testService.createTest(
            snippetId,
            request,
            jwt,
        )
    }

    @GetMapping
    fun listTests(
        @PathVariable snippetId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): List<TestResponseDto> {

        return testService.listTests(
            snippetId,
            jwt,
        )
    }

    @GetMapping("/{testId}")
    fun getTest(
        @PathVariable snippetId: UUID,

        @PathVariable testId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): TestResponseDto {

        return testService.getTest(
            snippetId,
            testId,
            jwt,
        )
    }

    @PutMapping("/{testId}")
    fun updateTest(
        @PathVariable snippetId: UUID,

        @PathVariable testId: UUID,

        @Valid @RequestBody request: TestCreateRequest,

        @AuthenticationPrincipal jwt: Jwt,
    ): TestResponseDto {

        return testService.updateTest(
            snippetId,
            testId,
            request,
            jwt,
        )
    }

    @DeleteMapping("/{testId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteTest(
        @PathVariable snippetId: UUID,

        @PathVariable testId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ) {

        testService.deleteTest(
            snippetId,
            testId,
            jwt,
        )
    }

    @PostMapping("/{testId}/execute")
    fun executeTest(
        @PathVariable snippetId: UUID,

        @PathVariable testId: UUID,

        @AuthenticationPrincipal jwt: Jwt,
    ): TestRunResponse {

        return testService.executeTest(
            snippetId,
            testId,
            jwt,
        )
    }
}