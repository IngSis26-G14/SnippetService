package com.snippetsearcher.snippet.dto

import java.util.UUID

data class GrantPermissionRequest(
    val snippetId: UUID,
    val targetUserEmail: String,
)
