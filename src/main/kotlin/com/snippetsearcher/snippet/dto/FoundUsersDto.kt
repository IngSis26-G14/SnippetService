package com.snippetsearcher.snippet.dto

data class FoundUsersDto(
    val totalCount: Int,
    val users: List<UIUserResponse>,
)
