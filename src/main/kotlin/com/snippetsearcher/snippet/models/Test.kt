package com.snippetsearcher.snippet.models

import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderColumn
import jakarta.persistence.Table
import java.util.UUID

@Entity
@Table(name = "Test")
data class Test(

    @Id
    val id: UUID,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "snippet_id", nullable = false)
    val snippet: Snippet,

    var name: String,

    @ElementCollection
    @CollectionTable(
        name = "test_input",
        joinColumns = [JoinColumn(name = "test_id")]
    )
    @OrderColumn(name = "position")
    @Column(name = "input_value")
    var input: List<String> = emptyList(),

    @ElementCollection
    @CollectionTable(
        name = "test_output",
        joinColumns = [JoinColumn(name = "test_id")]
    )
    @OrderColumn(name = "position")
    @Column(name = "output_value")
    var output: List<String> = emptyList(),

    @OneToMany(mappedBy = "test")
    val logs: Set<Log> = emptySet(),
)