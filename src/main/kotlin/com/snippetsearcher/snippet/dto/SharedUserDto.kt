package com.snippetsearcher.snippet.dto

data class SharedUserDto(
    val userId: String,
    val email: String?,
    val name: String?,
    val permission: String,
)