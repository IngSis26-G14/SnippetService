package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.models.Snippet
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit

@Service
class BackgroundTestProcessor(
    private val testPersistenceService: TestPersistenceService,
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
) {

    private val logger =
        LoggerFactory.getLogger(
            BackgroundTestProcessor::class.java
        )

    fun executeAll(
        snippet: Snippet,
    ) {

        val tests =
            testPersistenceService.listTests(
                snippet.id
            )

        if (tests.isEmpty()) {
            return
        }

        val content =
            assetServiceClient.getAsset(snippet.assetKey)

        tests.forEach { test ->

            val startTime = System.nanoTime()

            val execution =
                printScriptServiceClient.execute(
                    content = content,
                    version = snippet.version,
                    inputs = test.input,
                )

            val durationMs =
                TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - startTime
                )

            val passed =
                execution.success &&
                        execution.output == test.output

            testPersistenceService.recordExecution(
                snippetId = snippet.id,
                testId = test.id,
                executedTest = test,
                execution = execution,
                passed = passed,
                durationMs = durationMs,
            )

            logger.info(
                "Background test completed: " +
                        "snippetId={}, testId={}, passed={}",
                snippet.id,
                test.id,
                passed,
            )
        }
    }
}