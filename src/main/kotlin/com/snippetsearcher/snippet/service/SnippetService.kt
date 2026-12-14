package com.snippetsearcher.snippet.service

import com.snippetsearcher.snippet.client.AssetServiceClient
import com.snippetsearcher.snippet.client.AuthServiceClient
import com.snippetsearcher.snippet.client.PrintScriptServiceClient
import com.snippetsearcher.snippet.dto.Created
import com.snippetsearcher.snippet.dto.SnippetCreateRequest
import com.snippetsearcher.snippet.exception.SnippetValidationException
import com.snippetsearcher.snippet.extension.created
import com.snippetsearcher.snippet.extension.toSnippet
import com.snippetsearcher.snippet.repository.LanguageRepository
import com.snippetsearcher.snippet.repository.SnippetRepository
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import com.snippetsearcher.snippet.dto.SnippetContentDto
import com.snippetsearcher.snippet.dto.paginatedsnippets.PaginatedSnippetsResponse
import com.snippetsearcher.snippet.dto.paginatedsnippets.SnippetResponse
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import com.snippetsearcher.snippet.models.Snippet

@Service
class SnippetService(
    private val snippetRepository: SnippetRepository,
    private val languageRepository: LanguageRepository,
    private val authServiceClient: AuthServiceClient,
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val logService: LogService,
    private val snippetPersistenceService: SnippetPersistenceService,
) {

    private val logger = LoggerFactory.getLogger(
        SnippetService::class.java
    )

    fun createSnippet(
        request: SnippetCreateRequest,
        jwt: Jwt,
    ): Created {

        // 1. Validate and provision the authenticated user
        authServiceClient.validateUser(jwt)

        // 2. Retrieve the supported language
        val language = languageRepository
            .findByName(request.languageName)
            ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Unsupported programming language"
            )

        // 3. Validate the source code
        val validation = printScriptServiceClient.validate(
            content = request.code,
            version = request.version,
        )

        if (!validation.valid) {
            throw SnippetValidationException(
                "Invalid PrintScript source code",
                validation.errors,
            )
        }

        // 4. Generate a unique identifier
        val snippetId = UUID.randomUUID()

        val revision = UUID.randomUUID()
        val key = assetServiceClient.revisionKey(revision)
        val snippet = request.toSnippet(
            language = language,
            codeUrl = assetServiceClient.codeUrl(key),
            sourceRevision = revision,
            snippetId = snippetId,
        )

        assetServiceClient.storeAsset(key, request.code)
        // A commit failure can have an unknown outcome. Retain the uploaded bytes.
        val savedSnippet = snippetRepository.saveAndFlush(snippet)

        // 8. Register ownership
        try {

            authServiceClient.registerSnippet(
                snippetId,
                jwt,
            )

        } catch (ex: Exception) {

            logger.error(
                "Ownership registration failed for snippet {}. " +
                        "Reconciliation may be required.",
                snippetId,
                ex,
            )

            throw ex
        }

        // 9. Return the created identifier
        return savedSnippet.created()
    }

    fun getSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): SnippetContentDto {

        // 1. Check resource-level authorization
        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.canRead) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "You do not have permission to read this snippet"
            )
        }

        // 2. Retrieve metadata and language
        val snippet = snippetRepository
            .findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )

        // 3. Retrieve source code
        val content = assetServiceClient.getAsset(snippet.assetKey)

        // 4. Retrieve ownership information
        val ownership = authServiceClient
            .getAccessibleSnippets(jwt)
            .firstOrNull { it.snippetId == snippetId }
            ?: throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Missing snippet permission information"
            )

        // 5. Retrieve linting status
        val lintStatus = logService.getLatestLintStatus(snippetId)

        // 6. Build the response
        return SnippetContentDto(
            id = snippet.id,
            name = snippet.name,
            description = snippet.description,
            content = content,
            language = snippet.language.name,
            extension = "ps",
            version = snippet.version,
            author = ownership.ownerName
                ?: ownership.ownerEmail
                ?: ownership.ownerId
                ?: "Unknown",
            permission = permission.permission
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Missing permission type"
                ),
            compliance = lintStatus.status,
            createdAt = snippet.createdAt,
            updatedAt = snippet.updatedAt,
        )
    }

    fun listSnippets(
        jwt: Jwt,
        page: Int,
        pageSize: Int,
        name: String?,
        language: String?,
        scope: String,
        compliance: String,
        sortBy: String,
        direction: String,
    ): PaginatedSnippetsResponse {

        // 1. Validate pagination and filters
        if (page < 0 || pageSize !in 1..100) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid pagination parameters"
            )
        }

        if (scope !in setOf("all", "owned", "shared")) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid scope"
            )
        }

        if (compliance !in setOf(
                "all", "pending", "valid", "invalid"
            )
        ) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid compliance filter"
            )
        }

        if (sortBy !in setOf(
                "name", "createdAt", "updatedAt", "language", "compliance"
            )
        ) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid sort field"
            )
        }

        if (direction !in setOf("asc", "desc")) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid sort direction"
            )
        }

        // 2. Retrieve accessible snippets
        val permissions = authServiceClient
            .getAccessibleSnippets(jwt)
            .filter {
                it.permission in setOf("OWNER", "READ", "WRITE")
            }

        // 3. Filter according to ownership
        val filteredPermissions = when (scope) {
            "owned" -> permissions.filter {
                it.permission == "OWNER"
            }

            "shared" -> permissions.filter {
                it.permission == "READ" ||
                        it.permission == "WRITE"
            }

            else -> permissions
        }

        val permissionMap = filteredPermissions
            .associateBy { it.snippetId }

        // 4. Filter according to lint compliance
        val snippetIds = logService.getSnippetIdsByCompliance(
            permissionMap.keys.toList(),
            compliance,
        )

        // 5. Return an empty response if nothing is accessible
        if (snippetIds.isEmpty()) {
            return PaginatedSnippetsResponse(
                page = page,
                pageSize = pageSize,
                count = 0,
                snippets = emptyList(),
            )
        }

        // 6. Configure sorting. Compliance lives in the analysis logs, not in the snippet table, so
        // that order is applied in memory (see listSnippetsByCompliance).
        if (sortBy == "compliance") {
            return listSnippetsByCompliance(
                snippetIds, permissionMap, name, language, page, pageSize, ascending = direction == "asc",
            )
        }

        val sortProperty = when (sortBy) {
            "language" -> "language.name"
            else -> sortBy
        }

        val sortDirection = if (direction == "asc") {
            Sort.Direction.ASC
        } else {
            Sort.Direction.DESC
        }

        val sort = Sort.by(sortDirection, sortProperty)
            .and(Sort.by("id"))

        val pageable = PageRequest.of(
            page,
            pageSize,
            sort,
        )

        // 7. Query authorized snippet metadata
        val result = snippetRepository.findFilteredSnippets(
            snippetIds = snippetIds,
            name = name?.takeIf { it.isNotBlank() },
            language = language?.takeIf { it.isNotBlank() },
            pageable = pageable,
        )

        // 8. Convert entities into response DTOs
        val snippets = result.content.map { snippet ->
            toSnippetResponse(snippet, permissionMap.getValue(snippet.id), logService.getLatestLintStatus(snippet.id).status)
        }

        // 9. Return paginated results
        return PaginatedSnippetsResponse(
            page = page,
            pageSize = pageSize,
            count = result.totalElements,
            snippets = snippets,
        )
    }

    /**
     * `sortBy=compliance`: loads every snippet that matches the filters (newest first), orders them
     * by lint status and pages the result. A user's accessible snippets are a small set, and the
     * status is already read per snippet for the compliance filter.
     */
    private fun listSnippetsByCompliance(
        snippetIds: List<UUID>,
        permissionMap: Map<UUID, SnippetPermissionInformation>,
        name: String?,
        language: String?,
        page: Int,
        pageSize: Int,
        ascending: Boolean,
    ): PaginatedSnippetsResponse {
        val matching = snippetRepository.findFilteredSnippets(
            snippetIds = snippetIds,
            name = name?.takeIf { it.isNotBlank() },
            language = language?.takeIf { it.isNotBlank() },
            pageable = PageRequest.of(0, Int.MAX_VALUE, Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id"))),
        ).content

        val withStatus = matching.map { it to logService.getLatestLintStatus(it.id).status }
        val sorted = ComplianceOrder.sort(withStatus, ascending) { it.second }
        val pageItems = sorted.drop(page * pageSize).take(pageSize)

        return PaginatedSnippetsResponse(
            page = page,
            pageSize = pageSize,
            count = sorted.size.toLong(),
            snippets = pageItems.map { (snippet, status) ->
                toSnippetResponse(snippet, permissionMap.getValue(snippet.id), status)
            },
        )
    }

    private fun toSnippetResponse(
        snippet: Snippet,
        ownership: SnippetPermissionInformation,
        compliance: String,
    ) = SnippetResponse(
        id = snippet.id,
        name = snippet.name,
        description = snippet.description,
        language = snippet.language.name,
        extension = "ps",
        version = snippet.version,
        createdAt = snippet.createdAt.toString(),
        author = ownership.ownerName
            ?: ownership.ownerEmail
            ?: ownership.ownerId
            ?: "Unknown",
        compliance = compliance,
    )

    /** Partial update of content, name and description (see [SnippetUIUpdateRequest]). */
    fun updateSnippet(
        snippetId: UUID,
        request: SnippetUIUpdateRequest,
        jwt: Jwt,
    ) {
        // 0. Reject empty or invalid changes before calling other services
        val metadata = SnippetMetadataUpdate.from(request)

        // 1. Verify write permission
        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.canWrite) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "You do not have permission to modify this snippet"
            )
        }

        // 2. Retrieve existing snippet
        val snippet = snippetRepository
            .findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Snippet not found"
            )

        // 3. New source code: validate it, then store a new revision
        val content = request.content
        if (content != null) {
            val validation = printScriptServiceClient.validate(
                content = content,
                version = snippet.version,
            )

            if (!validation.valid) {
                throw SnippetValidationException(
                    "Invalid PrintScript source code",
                    validation.errors,
                )
            }

            val revision = UUID.randomUUID()
            val key = assetServiceClient.revisionKey(revision)
            assetServiceClient.storeAsset(key, content)
            snippetPersistenceService.replaceSource(
                snippetId, snippet.sourceRevision, revision, assetServiceClient.codeUrl(key),
            )
        }

        // 4. Name and description
        if (!metadata.isEmpty) {
            snippetPersistenceService.updateMetadata(snippetId, metadata)
        }
    }

    fun deleteSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ) {

        // 1. Verify ownership
        val permission = authServiceClient.getPermission(
            snippetId,
            jwt,
        )

        if (!permission.isOwner) {
            throw ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Only the owner can delete this snippet"
            )
        }

        // 2. Check that the snippet exists
        val snippet = snippetRepository
            .findByIdWithLanguage(snippetId)

        // Allows cleanup of remaining permissions if
        // metadata was deleted during an earlier attempt.
        if (snippet == null) {
            authServiceClient.unregisterSnippet(
                snippetId,
                jwt,
            )
            return
        }

        // Retain immutable assets for in-flight readers and later reconciliation.
        snippetPersistenceService.deleteSnippetMetadata(snippetId, snippet.sourceRevision)

        try {

            authServiceClient.unregisterSnippet(
                snippetId,
                jwt,
            )

        } catch (ex: Exception) {

            logger.error(
                "Failed to unregister permissions for snippet {}",
                snippetId,
                ex,
            )

            throw ex
        }
    }
}