package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.dto.SharedUserDto
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Service
class SharingService(
    private val authServiceClient: AuthServiceClient,
    private val lifecycle: com.snippetsearcher.snippet.service.OwnershipLifecycle,
    private val snippetRepository: SnippetRepository,
) {

    fun shareSnippet(
        snippetId: UUID,
        targetUserEmail: String,
        jwt: Jwt,
    ) {

        requireOwnership(snippetId, jwt)

        authServiceClient.grantPermission(
            snippetId = snippetId,
            targetUserEmail = targetUserEmail.trim(),
            jwt = jwt,
        )
    }

    fun getSharedUsers(
        snippetId: UUID,
        jwt: Jwt,
    ): List<SharedUserDto> {

        requireOwnership(snippetId, jwt)

        return authServiceClient
            .getSharedUsers(snippetId, jwt)
            .map { permission ->

                SharedUserDto(
                    userId = permission.ownerId
                        ?: throw ResponseStatusException(
                            HttpStatus.BAD_GATEWAY,
                            "Missing shared user identifier"
                        ),
                    email = permission.ownerEmail,
                    name = permission.ownerName,
                    permission = permission.permission,
                )
            }
    }

    fun revokePermission(
        snippetId: UUID,
        targetUserId: String,
        jwt: Jwt,
    ) {

        requireOwnership(snippetId, jwt)

        authServiceClient.revokePermission(
            snippetId = snippetId,
            targetUserId = targetUserId,
            jwt = jwt,
        )
    }

    private fun requireOwnership(
        snippetId: UUID,
        jwt: Jwt,
    ) {

        val localOwner = lifecycle.requireActive(snippetId)
        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.isOwner || permission.userId != localOwner) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only the owner can manage snippet permissions"
            )
        }

        if (!snippetRepository.existsById(snippetId)) {
            throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )
        }
    }
}
