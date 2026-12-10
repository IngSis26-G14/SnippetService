package com.snippetsearcher.snippet.dto

data class SnippetCreateRequest(
    val name: String,
    val description: String?,
    val code: String,
    val languageName: String,
    val version: String,
)
