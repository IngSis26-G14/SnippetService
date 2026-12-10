package com.snippetsearcher.snippet.dto.validation

data class LintResultDTO(
    val errors: List<LintErrorDTO>,
)
