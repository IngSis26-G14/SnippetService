package com.snippetsearcher.snippet.models

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.util.UUID

@Entity
@Table(name = "format_config")
data class FormatConfig(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val userId: String,

    @Column(nullable = false, columnDefinition = "TEXT")
    var config: String,

    @Column(nullable = false)
    var revision: UUID = UUID.randomUUID(),
)