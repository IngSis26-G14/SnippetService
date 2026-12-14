package com.snippetsearcher.snippet.service

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ComplianceOrderTest {

    private data class Item(val id: Int, val status: String?)

    private val items = listOf(
        Item(1, "invalid"),
        Item(2, "valid"),
        Item(3, "pending"),
        Item(4, "valid"),
        Item(5, "failed"),
        Item(6, "invalid"),
    )

    @Test
    fun `ascending lists valid, then pending, then invalid`() {
        val sorted = ComplianceOrder.sort(items, ascending = true) { it.status }
        assertEquals(listOf(2, 4, 3, 1, 6, 5), sorted.map { it.id })
    }

    @Test
    fun `descending lists invalid first and keeps unknown statuses last`() {
        val sorted = ComplianceOrder.sort(items, ascending = false) { it.status }
        assertEquals(listOf(1, 6, 3, 2, 4, 5), sorted.map { it.id })
    }

    @Test
    fun `ties keep the incoming order`() {
        val sameStatus = listOf(Item(3, "valid"), Item(1, "valid"), Item(2, "valid"))
        assertEquals(listOf(3, 1, 2), ComplianceOrder.sort(sameStatus, ascending = true) { it.status }.map { it.id })
        assertEquals(listOf(3, 1, 2), ComplianceOrder.sort(sameStatus, ascending = false) { it.status }.map { it.id })
    }
}
