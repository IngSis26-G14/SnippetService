package com.snippetsearcher.snippet

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.validation.ValidationError
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import com.snippetsearcher.snippet.service.EngineRevalidationPersistence
import com.snippetsearcher.snippet.service.EngineRevalidationWorker
import com.snippetsearcher.snippet.service.EngineValidationCandidate
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.util.UUID

class EngineRevalidationWorkerTests {
    private val engine = Mockito.mock(PrintScriptServiceClient::class.java)
    private val assets = Mockito.mock(AssetServiceClient::class.java)
    private val ledger = Mockito.mock(EngineRevalidationPersistence::class.java)
    private val worker = EngineRevalidationWorker(engine, assets, ledger, 10)
    private val candidate = EngineValidationCandidate(
        UUID.randomUUID(), UUID.randomUUID(), "source.ps", "1.0", "1.1.5",
    )

    @Test
    fun `engine change records invalid result for previously valid source without retry`() {
        val previous = candidate.copy(engineVersion = "1.1.4")
        val accepted = ValidationResponse(true, emptyList())
        val rejected = ValidationResponse(false, listOf(ValidationError("Syntax changed", 1, 1, "syntax")))
        val source = "println(1);"
        Mockito.`when`(engine.engineVersion()).thenReturn(previous.engineVersion, candidate.engineVersion)
        Mockito.`when`(assets.getAsset(candidate.assetKey)).thenReturn(source)
        for ((work, result) in listOf(previous to accepted, candidate to rejected)) {
            Mockito.`when`(ledger.eligible(work.engineVersion, 10)).thenReturn(listOf(work))
            Mockito.`when`(engine.validateForEngine(source, work.languageVersion, work.engineVersion)).thenReturn(result)
            worker.revalidate()
            Mockito.verify(ledger).eligible(work.engineVersion, 10)
            Mockito.verify(ledger).complete(work, result)
        }
        Mockito.verifyNoMoreInteractions(ledger)
    }

    @Test
    fun `failed asset fetch schedules retry and does not block the rest of the batch`() {
        val next = candidate.copy(snippetId = UUID.randomUUID(), sourceRevision = UUID.randomUUID(), assetKey = "next.ps")
        val failure = IllegalStateException("Asset unavailable")
        val accepted = ValidationResponse(true, emptyList())
        Mockito.`when`(engine.engineVersion()).thenReturn(candidate.engineVersion)
        Mockito.`when`(ledger.eligible(candidate.engineVersion, 10)).thenReturn(listOf(candidate, next))
        Mockito.`when`(assets.getAsset(candidate.assetKey)).thenThrow(failure)
        Mockito.`when`(assets.getAsset(next.assetKey)).thenReturn("println(2);")
        Mockito.`when`(engine.validateForEngine("println(2);", next.languageVersion, next.engineVersion)).thenReturn(accepted)

        worker.revalidate()

        Mockito.verify(ledger).eligible(candidate.engineVersion, 10)
        Mockito.verify(ledger).retry(candidate, failure)
        Mockito.verify(ledger).complete(next, accepted)
        Mockito.verifyNoMoreInteractions(ledger)
    }

    @Test
    fun `failed discovery never reuses a cached release`() {
        Mockito.`when`(engine.engineVersion()).thenReturn(candidate.engineVersion).thenThrow(IllegalStateException())
        Mockito.`when`(ledger.eligible(candidate.engineVersion, 10)).thenReturn(emptyList())
        worker.revalidate()
        worker.revalidate()
        Mockito.verify(engine, Mockito.times(2)).engineVersion()
        Mockito.verify(ledger).eligible(candidate.engineVersion, 10)
        Mockito.verifyNoMoreInteractions(ledger)
        Mockito.verifyNoInteractions(assets)
    }
}
