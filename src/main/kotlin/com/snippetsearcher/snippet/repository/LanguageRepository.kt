package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Language
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface LanguageRepository : JpaRepository<Language, UUID> {
    fun findByName(name: String): Language?
}
