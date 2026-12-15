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
import org.springframework.data.domain.Pageable
import com.snippetsearcher.snippet.dto.snippets.SnippetPermissionInformation
import org.springframework.data.domain.Sort
import com.snippetsearcher.snippet.dto.SnippetUIUpdateRequest

@Service
class SnippetService(
    private val snippetRepository: SnippetRepository,
    private val languageRepository: LanguageRepository,
    private val authServiceClient: AuthServiceClient,
    private val assetServiceClient: AssetServiceClient,
    private val printScriptServiceClient: PrintScriptServiceClient,
    private val logService: LogService,
    private val snippetPersistenceService: SnippetPersistenceService,
    private val lifecycle: OwnershipLifecycle,
    private val engineHistory: EngineRevalidationPersistence,
    private val userProvider: com.snippetsearcher.snippet.security.AuthenticatedUserProvider,
) {

    private val logger = LoggerFactory.getLogger(
        SnippetService::class.java
    )

    fun createSnippet(
        request: SnippetCreateRequest,
        jwt: Jwt,
    ): Created {

        // 1. Validate and provision the authenticated user
        val ownerId = userProvider.getUserId(jwt)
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
        lifecycle.create(snippet, ownerId)
        val registration = lifecycle.get(snippetId)!!
        try {
            authServiceClient.registerSnippet(snippetId, ownerId)
            if (lifecycle.activate(snippetId, ownerId)) return Created(snippetId.toString())
        } catch (exception: Exception) {
            logger.warn("Ownership registration pending for {}", snippetId)
            lifecycle.fail(registration, exception)
        }
        val current = lifecycle.get(snippetId)
        if (current?.state == "ACTIVE" && current.owner == ownerId) return Created(snippetId.toString())
        if (current?.state != "PENDING_REGISTRATION" || current.owner != ownerId) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Ownership registration changed unexpectedly")
        }
        throw PendingCreation(snippetId)
    }

    fun getSnippet(
        snippetId: UUID,
        jwt: Jwt,
    ): SnippetContentDto {

        // 1. Check resource-level authorization
        val localOwner = lifecycle.requireActive(snippetId)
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
        if (ownership.requireOwnerId() != localOwner) {
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Ownership mismatch")
        }

        // 5. Retrieve linting status
        val lintStatus = logService.getLatestLintStatus(
            snippetId = snippet.id,
            ownerId = ownership.requireOwnerId(),
            sourceRevision = snippet.sourceRevision,
        )
        // 6. Build the response
        return SnippetContentDto(
            lastEngineValidation = engineHistory.lastCompleted(snippet.id, snippet.sourceRevision),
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
                it.permission in setOf("OWNER", "READ", "WRITE") &&
                    lifecycle.get(it.snippetId)?.let { local ->
                        local.state == "ACTIVE" && local.owner == it.requireOwnerId()
                    } == true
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

        val ownersBySnippetId =
            permissionMap.mapValues { (_, ownership) ->

                ownership.requireOwnerId()
            }

        // Compliance sorting must happen before pagination, using the same status for
        // filtering, sorting and the response. Only authorized ACTIVE snippets are considered.
        if (sortBy == "compliance") {
            return listByCompliance(permissionMap, name, language, compliance, page, pageSize, direction == "asc")
        }

        // 4. Filter according to lint compliance
        val snippetIds = logService.getSnippetIdsByCompliance(
            ownersBySnippetId,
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

        // 6. Configure sorting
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

            val ownership = permissionMap.getValue(snippet.id)

            SnippetResponse(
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
                compliance = logService.getLatestLintStatus(
                    snippetId = snippet.id,
                    ownerId = ownership.requireOwnerId(),
                    sourceRevision = snippet.sourceRevision,
                ).status,
            )
        }

        // 9. Return paginated results
        return PaginatedSnippetsResponse(
            page = page,
            pageSize = pageSize,
            count = result.totalElements,
            snippets = snippets,
        )
    }

    private fun listByCompliance(
        permissions: Map<UUID, SnippetPermissionInformation>,
        name: String?,
        language: String?,
        compliance: String,
        page: Int,
        pageSize: Int,
        ascending: Boolean,
    ): PaginatedSnippetsResponse {
        if (permissions.isEmpty()) return PaginatedSnippetsResponse(page, pageSize, 0, emptyList())
        // Stable tie order: newest first, then UUID. Filter by name and language in SQL.
        val candidates = snippetRepository.findFilteredSnippets(
            snippetIds = permissions.keys.toList(),
            name = name?.takeIf { it.isNotBlank() },
            language = language?.takeIf { it.isNotBlank() },
            pageable = Pageable.unpaged(Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id"))),
        ).content
        val matching = candidates.mapNotNull { snippet ->
            val ownership = permissions.getValue(snippet.id)
            val status = logService.getLatestLintStatus(
                snippetId = snippet.id,
                ownerId = ownership.requireOwnerId(),
                sourceRevision = snippet.sourceRevision,
            ).status
            if (compliance != "all" && compliance != status) null
            else SnippetResponse(
                id = snippet.id,
                name = snippet.name,
                description = snippet.description,
                language = snippet.language.name,
                extension = "ps",
                version = snippet.version,
                createdAt = snippet.createdAt.toString(),
                author = ownership.ownerName ?: ownership.ownerEmail ?: ownership.ownerId ?: "Unknown",
                compliance = status,
            )
        }
        val ordered = ComplianceOrder.sort(matching, ascending) { it.compliance }
        // Calculate with Long: page * pageSize can overflow an Int for a large valid page.
        val offset = page.toLong() * pageSize
        val items = if (offset >= ordered.size.toLong()) emptyList()
            else ordered.drop(offset.toInt()).take(pageSize)
        return PaginatedSnippetsResponse(page, pageSize, ordered.size.toLong(), items)
    }

    /** Partial update. External calls prepare an immutable revision before the local transaction. */
    fun updateSnippet(
        snippetId: UUID,
        request: SnippetUIUpdateRequest,
        jwt: Jwt,
    ) {
        val metadata = SnippetMetadataUpdate.from(request)
        lifecycle.requireActive(snippetId)
        val permission = authServiceClient.getPermission(snippetId, jwt)
        if (!permission.canWrite) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have permission to modify this snippet")
        }

        val snippet = snippetRepository.findByIdWithLanguage(snippetId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Snippet not found")

        val targetLanguage = metadata.languageName?.let { name ->
            // This service currently routes all execution/analysis to PrintScriptService.
            if (name != "PrintScript") {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported programming language")
            }
            languageRepository.findByName(name)
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported programming language")
        } ?: snippet.language
        val targetVersion = metadata.version ?: snippet.version

        val changesExecution = request.content != null || targetLanguage.id != snippet.language.id ||
            targetVersion != snippet.version

        if (!changesExecution) {
            if (metadata.hasDisplayChanges) {
                snippetPersistenceService.updateMetadata(snippetId, snippet.sourceRevision, metadata)
            }
            return
        }

        if (targetLanguage.name != "PrintScript" || targetVersion !in setOf("1.0", "1.1")) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported language or version")
        }
        // A version-only change must validate the existing immutable source with the new version.
        val content = request.content ?: assetServiceClient.getAsset(snippet.assetKey)
        val validation = printScriptServiceClient.validate(content = content, version = targetVersion)
        if (!validation.valid) {
            throw SnippetValidationException("Invalid PrintScript source code", validation.errors)
        }

        val revision = UUID.randomUUID()
        val key = assetServiceClient.revisionKey(revision)
        assetServiceClient.storeAsset(key, content)
        // Never remove uploaded bytes on an ambiguous commit failure. The old pointer remains valid
        // on rollback, and an unreferenced immutable asset can be collected separately.
        snippetPersistenceService.replaceSource(
            snippetId = snippetId,
            expectedRevision = snippet.sourceRevision,
            newRevision = revision,
            codeUrl = assetServiceClient.codeUrl(key),
            metadata = metadata,
            languageId = targetLanguage.id,
            version = targetVersion,
        )
    }

    fun lifecycleStatus(id: UUID, jwt: Jwt): String {
        val owner = userProvider.getUserId(jwt)
        val record = lifecycle.get(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (record.owner != owner) throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return record.state
    }

    fun deleteSnippet(snippetId: UUID, jwt: Jwt) {
        val requester = userProvider.getUserId(jwt)
        val record = lifecycle.get(snippetId) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        if (record.owner != requester) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        when (record.state) {
            "PENDING_REGISTRATION", "UNRESOLVED" -> throw ResponseStatusException(HttpStatus.CONFLICT, "Ownership pending")
            "ACTIVE" -> {
                val permission = authServiceClient.getPermission(snippetId, jwt)
                if (!permission.isOwner) throw ResponseStatusException(HttpStatus.FORBIDDEN)
                val snippet = snippetRepository.findByIdWithLanguage(snippetId)
                    ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
                snippetPersistenceService.deleteSnippetMetadata(snippetId, snippet.sourceRevision)
            }
            "DELETED" -> return
            "PENDING_DELETION" -> Unit
        }
        val current = lifecycle.get(snippetId)
        if (current?.state == "DELETED" && current.owner == requester) return
        val deletion = current
            ?.takeIf { it.state == "PENDING_DELETION" && it.owner == requester }
            ?: throw ResponseStatusException(HttpStatus.CONFLICT, "Ownership deletion changed unexpectedly")
        try {
            authServiceClient.unregisterSnippet(snippetId, requester)
            lifecycle.deleted(snippetId, requester)
        } catch (exception: Exception) {
            logger.warn("Permission cleanup pending for {}", snippetId)
            lifecycle.fail(deletion, exception)
        }
    }
}
class PendingCreation(val snippetId: UUID) : RuntimeException("Ownership registration pending")
