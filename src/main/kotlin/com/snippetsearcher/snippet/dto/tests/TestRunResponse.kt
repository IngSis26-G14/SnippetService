package com.snippetsearcher.snippet.dto.tests

import com.snippetsearcher.snippet.dto.validation.ValidationError
import java.util.UUID

data class TestRunResponse(
    val testId: UUID,
    val status: String,
    val actualOutput: List<String>,
    val expectedOutput: List<String>,
    val errors: List<ValidationError>,
    val durationMs: Long,
    val logId: UUID,
)