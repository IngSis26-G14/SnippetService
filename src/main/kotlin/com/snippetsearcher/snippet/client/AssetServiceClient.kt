package com.snippetsearcher.snippet.client

import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.server.ResponseStatusException
import java.nio.charset.StandardCharsets
import java.util.UUID

@Component
class AssetServiceClient(
    restClientBuilder: RestClient.Builder,

    @Value("\${services.asset.base-url}")
    baseUrl: String,
) {

    private val client = restClientBuilder
        .clone()
        .baseUrl(baseUrl)
        .build()

    private val container = "snippets"

    fun storeAsset(snippetId: UUID, content: String) {
        callAssetService {
            client.put()
                .uri(
                    "/v1/asset/{container}/{key}",
                    container,
                    assetKey(snippetId)
                )
                .contentType(
                    MediaType("text", "plain", StandardCharsets.UTF_8)
                )
                .body(content)
                .retrieve()
                .toBodilessEntity()
        }
    }

    fun getAsset(snippetId: UUID): String {
        return callAssetService {
            val content = client.get()
                .uri(
                    "/v1/asset/{container}/{key}",
                    container,
                    assetKey(snippetId)
                )
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .retrieve()
                .body(ByteArray::class.java)
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Empty response from asset-service"
                )

            String(content, StandardCharsets.UTF_8)
        }
    }

    fun deleteAsset(snippetId: UUID) {
        callAssetService {
            client.delete()
                .uri(
                    "/v1/asset/{container}/{key}",
                    container,
                    assetKey(snippetId)
                )
                .retrieve()
                .toBodilessEntity()
        }
    }

    fun assetKey(snippetId: UUID): String {
        return "$snippetId.ps"
    }

    private fun <T> callAssetService(
        action: () -> T,
    ): T {
        try {
            return action()
        } catch (ex: ResourceAccessException) {
            throw ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Asset-service is unavailable"
            )
        } catch (ex: RestClientResponseException) {
            val status = when (ex.statusCode.value()) {
                404 -> HttpStatus.NOT_FOUND
                409 -> HttpStatus.CONFLICT
                else -> HttpStatus.BAD_GATEWAY
            }

            throw ResponseStatusException(
                status,
                "Asset-service rejected the request"
            )
        } catch (ex: RestClientException) {
            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Invalid response from asset-service"
            )
        }
    }
}