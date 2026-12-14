package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Normalized partial update; content is deliberately left untrimmed. */
data class SnippetMetadataUpdate(
    val name: String?,
    val descriptionChanged: Boolean,
    val description: String?,
    val languageName: String? = null,
    val version: String? = null,
) {
    val isEmpty: Boolean
        get() = name == null && !descriptionChanged && languageName == null && version == null

    val hasDisplayChanges: Boolean
        get() = name != null || descriptionChanged

    companion object {
        fun from(request: SnippetUIUpdateRequest): SnippetMetadataUpdate {
            if (request.content == null && request.name == null && request.description == null &&
                request.languageName == null && request.version == null
            ) throw badRequest("Nothing to update")

            if (request.content != null && (request.content.isBlank() || request.content.length > 100_000)) {
                throw badRequest("Content must be nonblank and at most 100000 characters")
            }

            val name = normalizeNonblank(request.name, "Name")
            val language = normalizeNonblank(request.languageName, "Language")
            val version = normalizeNonblank(request.version, "Version")
            if (request.description != null && request.description.length > 255) {
                throw badRequest("Description must be at most 255 characters")
            }
            if (version != null && version !in setOf("1.0", "1.1")) {
                throw badRequest("Unsupported PrintScript version")
            }

            return SnippetMetadataUpdate(
                name = name,
                descriptionChanged = request.description != null,
                description = request.description?.trim()?.ifEmpty { null },
                languageName = language,
                version = version,
            )
        }

        private fun normalizeNonblank(value: String?, field: String): String? {
            if (value == null) return null
            if (value.length > 255 || value.isBlank()) {
                throw badRequest("$field must be nonblank and at most 255 characters")
            }
            return value.trim()
        }

        private fun badRequest(message: String) = ResponseStatusException(HttpStatus.BAD_REQUEST, message)
    }
}
