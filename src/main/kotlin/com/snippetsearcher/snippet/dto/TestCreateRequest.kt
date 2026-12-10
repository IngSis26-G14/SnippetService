package com.snippetsearcher.snippet.dto

data class TestCreateRequest(
    val name: String,
    val input: List<String> = emptyList(),
    val output: List<String> = emptyList(),
)
