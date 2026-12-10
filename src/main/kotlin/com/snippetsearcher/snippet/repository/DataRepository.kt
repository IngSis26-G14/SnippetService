package com.snippetsearcher.snippet.repository

import com.snippetsearcher.snippet.models.Data
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface DataRepository : JpaRepository<Data, UUID> {
    fun findByLogId(logId: UUID): List<Data>
}
