package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Component
@ConditionalOnProperty(name = ["app.engine-revalidation.enabled"], havingValue = "true")
class EngineRevalidationWorker(
    private val engines: PrintScriptServiceClient,
    private val assets: AssetServiceClient,
    private val persistence: EngineRevalidationPersistence,
    @Value("\${app.engine-revalidation.batch-size:10}") private val batchSize: Int,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private var observedEngine: String? = null

    @Scheduled(fixedDelayString = "\${app.engine-revalidation.interval-ms:10000}")
    fun revalidate() {
        val engine = try {
            engines.engineVersion()
        } catch (failure: Exception) {
            logger.warn("Engine discovery unavailable: {}", failure.javaClass.simpleName)
            return
        }
        if (observedEngine != engine) {
            logger.info("Observed PrintScript engine release: {}", engine)
            observedEngine = engine
        }
        for (candidate in persistence.eligible(engine, batchSize.coerceIn(1, 100))) {
            try {
                val content = assets.getAsset(candidate.assetKey)
                val response = engines.validateForEngine(content, candidate.languageVersion, engine)
                if (persistence.complete(candidate, response)) {
                    logger.info("Engine revalidation completed: snippet={} engine={} valid={}",
                        candidate.snippetId, engine, response.valid)
                }
            } catch (failure: Exception) {
                logger.warn("Engine revalidation retry: snippet={} engine={} reason={}",
                    candidate.snippetId, engine, failure.javaClass.simpleName)
                try {
                    persistence.retry(candidate, failure)
                } catch (recordingFailure: Exception) {
                    logger.warn("Could not record revalidation retry: {}", recordingFailure.javaClass.simpleName)
                }
            }
        }
    }
}
