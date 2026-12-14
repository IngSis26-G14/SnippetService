package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.TestResponseDto
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse
import com.snippetsearcher.snippet.models.Snippet
import org.springframework.stereotype.Service
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ComputedTestExecution(
    val test: TestResponseDto,
    val execution: ExecutionResponse,
    val passed: Boolean,
    val durationMs: Long,
)

data class ComputedTestBatch(
    val snippetId: UUID,
    val sourceRevision: UUID,
    val results: List<ComputedTestExecution>,
)

@Service
class BackgroundTestProcessor(
    private val testPersistenceService: TestPersistenceService,
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
) {

    // Preserve compatibility with the existing event processor.
    // V9 will subsequently use computeAll and atomic completion.

    fun executeAll(
        snippet: Snippet,
    ) {

        val batch = computeAll(snippet)

        testPersistenceService.recordBatch(batch)
    }

    // Compute the complete batch without persisting results.

    fun computeAll(
        snippet: Snippet,
        beforeRemoteCall: () -> Unit = {},
    ): ComputedTestBatch {

        val sourceRevision = snippet.sourceRevision

        val tests = testPersistenceService
            .listTests(snippet.id)
            .sortedBy { it.id }

        if (tests.isEmpty()) {

            return ComputedTestBatch(
                snippetId = snippet.id,
                sourceRevision = sourceRevision,
                results = emptyList(),
            )
        }

        // The callback will allow V9 to renew processing leases.

        beforeRemoteCall()

        val content = assetServiceClient.getAsset(
            snippet.assetKey,
        )

        val results = tests.map { test ->

            beforeRemoteCall()

            val startTime = System.nanoTime()

            val execution = printScriptServiceClient.execute(
                content = content,
                version = snippet.version,
                inputs = test.input,
            )

            val durationMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - startTime,
            )

            val passed =
                execution.success &&
                        execution.output == test.output

            ComputedTestExecution(
                test = test,
                execution = execution,
                passed = passed,
                durationMs = durationMs,
            )
        }

        return ComputedTestBatch(
            snippetId = snippet.id,
            sourceRevision = sourceRevision,
            results = results,
        )
    }
}