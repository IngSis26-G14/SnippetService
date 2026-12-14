package com.snippetsearcher.snippet.client

import com.snippetsearcher.snippet.dto.snippets.PermissionCheckResponse
import com.snippetsearcher.snippet.dto.snippets.RegisterSnippetRequest
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import com.snippetsearcher.snippet.dto.snippets.ValidateTokenResponse
import com.snippetsearcher.snippet.security.AuthenticatedUserProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import com.snippetsearcher.snippet.dto.FoundUsersDto
import com.snippetsearcher.snippet.dto.GrantPermissionRequest
import org.springframework.http.MediaType

@Component
class AuthServiceClient(
    restClientBuilder: RestClient.Builder,

    @Value("\${services.auth.base-url}")
    baseUrl: String,

    @Value("\${services.api-key}")
    private val serviceApiKey: String,

    private val authenticatedUserProvider: AuthenticatedUserProvider,
) {

    private val client = restClientBuilder
        .clone()
        .baseUrl(baseUrl)
        .build()

    fun validateUser(jwt: Jwt): ValidateTokenResponse {
        val userId = authenticatedUserProvider.getUserId(jwt)

        return callAuthService {
            val user = client.get()
                .uri("/auth/validate")
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .body(ValidateTokenResponse::class.java)
                ?: emptyResponse()

            if (user.userId != userId) {
                throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Unexpected identity from auth-service"
                )
            }

            user
        }
    }

    fun getPermission(
        snippetId: UUID,
        jwt: Jwt,
    ): PermissionCheckResponse {
        val userId = authenticatedUserProvider.getUserId(jwt)

        return callAuthService {
            val permission = client.get()
                .uri("/permissions/{snippetId}", snippetId)
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .body(PermissionCheckResponse::class.java)
                ?: emptyResponse()

            if (permission.userId != userId ||
                permission.snippetId != snippetId
            ) {
                throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Unexpected permission response"
                )
            }

            permission
        }
    }

    fun getAccessibleSnippets(
        jwt: Jwt,
    ): List<SnippetPermissionInformation> {
        authenticatedUserProvider.getUserId(jwt)

        return callAuthService {
            client.get()
                .uri("/permissions")
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .body(
                    object : ParameterizedTypeReference<
                            List<SnippetPermissionInformation>
                            >() {}
                )
                ?: emptyResponse()
        }
    }

    data class OwnerResponse(val snippetId: UUID, val ownerId: String)

    fun getSnippetOwner(snippetId: UUID): String? {
        return try {
            val response = callAuthService(internal = true) {
                client.get().uri("/internal/permissions/{snippetId}/owner", snippetId)
                    .header("X-API-Key", serviceApiKey).retrieve().body(OwnerResponse::class.java)
                    ?: emptyResponse()
            }
            if (response.snippetId != snippetId || response.ownerId.isBlank()) {
                throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid owner response")
            }
            response.ownerId
        } catch (ex: ResponseStatusException) {
            if (ex.statusCode == HttpStatus.NOT_FOUND) null else throw ex
        }
    }

    fun registerSnippet(snippetId: UUID, ownerId: String) {
        require(ownerId.isNotBlank())
        callAuthService(internal = true) {
            client.post().uri("/internal/permissions/register")
                .header("X-API-Key", serviceApiKey)
                .body(RegisterSnippetRequest(snippetId, ownerId))
                .retrieve().toBodilessEntity()
        }
    }

    fun unregisterSnippet(snippetId: UUID, requesterId: String) {
        require(requesterId.isNotBlank())
        callAuthService(internal = true) {
            client.delete().uri { builder ->
                builder.path("/internal/permissions/{snippetId}")
                    .queryParam("requesterId", "{requesterId}")
                    .build(snippetId, requesterId)
            }.header("X-API-Key", serviceApiKey).retrieve().toBodilessEntity()
        }
    }

    private fun emptyResponse(): Nothing {
        throw ResponseStatusException(
            HttpStatus.BAD_GATEWAY,
            "Empty response from auth-service"
        )
    }

    private fun <T> callAuthService(
        internal: Boolean = false,
        action: () -> T,
    ): T {
        try {
            return action()
        } catch (ex: ResourceAccessException) {
            throw ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Auth-service is unavailable"
            )
        } catch (ex: RestClientResponseException) {
            val status = when (ex.statusCode.value()) {

                400 -> HttpStatus.BAD_REQUEST

                401 -> if (internal) {
                    HttpStatus.BAD_GATEWAY
                } else {
                    HttpStatus.UNAUTHORIZED
                }

                403 -> HttpStatus.FORBIDDEN
                404 -> HttpStatus.NOT_FOUND
                409 -> HttpStatus.CONFLICT

                else -> HttpStatus.BAD_GATEWAY
            }
            throw ResponseStatusException(
                status,
                "Auth-service rejected the request"
            )
        } catch (ex: RestClientException) {
            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Invalid response from auth-service"
            )
        }
    }

    fun searchUsers(
        email: String,
        page: Int,
        pageSize: Int,
        jwt: Jwt,
    ): FoundUsersDto {

        authenticatedUserProvider.getUserId(jwt)

        return callAuthService {
            client.get()
                .uri { builder ->
                    builder
                        .path("/users")
                        .queryParam("email", "{email}")
                        .queryParam("page", page)
                        .queryParam("pageSize", pageSize)
                        .build(email)
                }
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .body(FoundUsersDto::class.java)
                ?: emptyResponse()
        }
    }

    fun grantPermission(
        snippetId: UUID,
        targetUserEmail: String,
        jwt: Jwt,
    ) {

        authenticatedUserProvider.getUserId(jwt)

        callAuthService {
            client.post()
                .uri("/permissions/grant")
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    GrantPermissionRequest(
                        snippetId = snippetId,
                        targetUserEmail = targetUserEmail,
                    )
                )
                .retrieve()
                .toBodilessEntity()
        }
    }

    fun getSharedUsers(
        snippetId: UUID,
        jwt: Jwt,
    ): List<SnippetPermissionInformation> {

        authenticatedUserProvider.getUserId(jwt)

        return callAuthService {
            client.get()
                .uri(
                    "/permissions/{snippetId}/users",
                    snippetId,
                )
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .body(
                    object : ParameterizedTypeReference<
                            List<SnippetPermissionInformation>
                            >() {}
                )
                ?: emptyResponse()
        }
    }

    fun revokePermission(
        snippetId: UUID,
        targetUserId: String,
        jwt: Jwt,
    ) {

        authenticatedUserProvider.getUserId(jwt)

        callAuthService {
            client.delete()
                .uri(
                    "/permissions/{snippetId}/users/{userId}",
                    snippetId,
                    targetUserId,
                )
                .headers {
                    it.setBearerAuth(jwt.tokenValue)
                }
                .retrieve()
                .toBodilessEntity()
        }
    }
}