package com.snippetsearcher.snippet.client

import com.snippetsearcher.snippet.dto.validation.ValidationRequest
import com.snippetsearcher.snippet.dto.validation.ValidationResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import org.springframework.web.server.ResponseStatusException
import com.snippetsearcher.snippet.dto.validation.ExecutionRequest
import com.snippetsearcher.snippet.dto.validation.ExecutionResponse

@Component
class PrintScriptServiceClient(
    restClientBuilder: RestClient.Builder,

    @Value("\${services.printscript.base-url}")
    baseUrl: String,
) {

    private val client = restClientBuilder
        .clone()
        .baseUrl(baseUrl)
        .build()

    fun validate(
        content: String,
        version: String,
    ): ValidationResponse {

        val request = ValidationRequest(
            version = version,
            content = content,
        )

        return callPrintScriptService {

            val response = client.post()
                .uri("/api/printscript/validate")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(ValidationResponse::class.java)
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Empty response from PrintScriptService"
                )

            if (response.valid != response.errors.isEmpty()) {
                throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Inconsistent validation response"
                )
            }

            response
        }
    }

    private fun <T> callPrintScriptService(
        action: () -> T,
    ): T {

        try {
            return action()

        } catch (ex: ResourceAccessException) {
            throw ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "PrintScriptService is unavailable",
                ex,
            )

        } catch (ex: RestClientException) {
            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "PrintScriptService request failed",
                ex,
            )
        }
    }

    fun execute(
        content: String,
        version: String,
        inputs: List<String>,
    ): ExecutionResponse {

        val request = ExecutionRequest(
            version = version,
            content = content,
            inputs = inputs,
        )

        return callPrintScriptService {

            client.post()
                .uri("/api/printscript/execute")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(ExecutionResponse::class.java)
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Empty execution response from PrintScriptService"
                )
        }
    }
}