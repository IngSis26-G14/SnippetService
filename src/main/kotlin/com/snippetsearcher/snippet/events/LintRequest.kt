package com.snippetsearcher.snippet.events

data class LintRequest(
    val userId: String = "",
    val snippetId: String = "",
)
