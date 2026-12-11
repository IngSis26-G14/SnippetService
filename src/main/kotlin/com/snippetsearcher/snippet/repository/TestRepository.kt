package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Test
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface TestRepository : JpaRepository<Test, UUID> {

    fun findBySnippetId(
        snippetId: UUID,
    ): List<Test>

    fun findByIdAndSnippetId(
        id: UUID,
        snippetId: UUID,
    ): Test?
}