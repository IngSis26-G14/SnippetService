package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Tag
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface TagRepository : JpaRepository<Tag, UUID> {
    fun findByName(name: String): Tag?
}
