package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.FormatConfig
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
interface FormatConfigRepository : JpaRepository<FormatConfig, UUID> {
    fun findByUserId(userId: String): FormatConfig?
}
