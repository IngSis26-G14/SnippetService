package com.snippetsearcher.snippet.models

import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.util.UUID

@Entity
@Table(name = "Language")
data class Language(
    @Id
    val id: UUID,
    val name: String, // PrintScript, Python, Java, Kotlin, etc.
    // val extension: String // ej: ps, kt, java, py
)

// Archivos.db
// algo de Spring -> para poder poner Language del Snippet
