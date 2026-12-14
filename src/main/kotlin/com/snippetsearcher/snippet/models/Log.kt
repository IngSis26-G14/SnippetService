package com.snippetsearcher.snippet.models

import jakarta.persistence.CascadeType
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.Table
import java.time.LocalDateTime
import java.util.UUID
import jakarta.persistence.Column

@Entity
@Table(name = "Log")
class Log(
    @Id
    val id: UUID,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "tag_id", nullable = false)
    val tag: Tag,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "snippet_id")
    val snippet: Snippet?,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "test_id")
    val test: Test?,
    val date: LocalDateTime,
    @OneToMany(mappedBy = "log", cascade = [CascadeType.REMOVE], orphanRemoval = true)
    val dataEntries: Set<Data> = emptySet(),
    @Column(name = "source_revision")
    val sourceRevision: UUID? = null,

    @Column(name = "config_revision")
    val configRevision: UUID? = null,

    @Column(name = "config_owner_id")
    val configOwnerId: String? = null,
) {
    override fun hashCode(): Int = id.hashCode()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Log) return false
        return id == other.id
    }

    override fun toString(): String = "Log(id=$id, date=$date)"
}
