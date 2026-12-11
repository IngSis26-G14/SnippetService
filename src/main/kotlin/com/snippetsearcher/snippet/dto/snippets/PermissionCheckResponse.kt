package com.snippetsearcher.snippet.dto.snippets

import java.util.UUID

data class PermissionCheckResponse(
    val snippetId: UUID,
    val userId: String,
    val permission: String?,
    val canRead: Boolean,
    val canWrite: Boolean,
    val isOwner: Boolean,
)