package com.snippetsearcher.snippet.messaging

import com.snippetsearcher.snippet.events.AnalysisEvent
import com.snippetsearcher.snippet.events.AnalysisEventType
import com.snippetsearcher.snippet.repository.SnippetRepository
import com.snippetsearcher.snippet.service.AnalysisProcessor
import com.snippetsearcher.snippet.service.BackgroundTestProcessor
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
class AnalysisEventProcessor(
    private val snippetRepository: SnippetRepository,
    private val analysisProcessor: AnalysisProcessor,
    private val backgroundTestProcessor: BackgroundTestProcessor,
) {

    private val logger =
        LoggerFactory.getLogger(
            AnalysisEventProcessor::class.java
        )

    fun process(
        event: AnalysisEvent,
    ) {

        val snippet = snippetRepository
            .findByIdWithLanguage(event.snippetId)

        if (snippet == null) {

            logger.info(
                "Ignoring event for missing snippet: {}",
                event.snippetId,
            )

            return
        }

        when (event.type) {

            AnalysisEventType.FORMAT -> {

                val result = analysisProcessor.format(
                    snippet,
                    event.userId,
                )

                check(result.success) {
                    "Background formatting failed"
                }
            }

            AnalysisEventType.LINT -> {

                val result = analysisProcessor.lint(
                    snippet,
                    event.userId,
                )

                check(result.success) {
                    "Background linting failed"
                }
            }

            AnalysisEventType.TEST_EXECUTION -> {

                backgroundTestProcessor.executeAll(
                    snippet
                )
            }
        }

        logger.info(
            "Completed analysis event: {}",
            event.eventId,
        )
    }
}