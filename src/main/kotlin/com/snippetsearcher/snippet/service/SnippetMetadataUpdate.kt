package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Normalized metadata change from a [SnippetUIUpdateRequest]: null means "keep the current value". */
data class SnippetMetadataUpdate(
    val name: String?,
    val descriptionChanged: Boolean,
    val description: String?,
) {
    val isEmpty: Boolean get() = name == null && !descriptionChanged

    companion object {
        /** Validates the request and trims values. Throws 400 when it changes nothing or a value is invalid. */
        fun from(request: SnippetUIUpdateRequest): SnippetMetadataUpdate {
            if (request.content == null && request.name == null && request.description == null) {
                throw badRequest("Nothing to update: send content, name or description")
            }
            if (request.content != null && request.content.isBlank()) {
                throw badRequest("Content cannot be blank")
            }
            val name = request.name?.trim()
            if (name != null && name.isEmpty()) {
                throw badRequest("Name cannot be blank")
            }
            return SnippetMetadataUpdate(
                name = name,
                descriptionChanged = request.description != null,
                description = request.description?.trim()?.ifEmpty { null },
            )
        }

        private fun badRequest(message: String) = ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    }
}
