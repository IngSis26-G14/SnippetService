package com.snippetsearcher.snippet.service

/**
 * Order used by `sortBy=compliance`: ascending lists valid snippets first, then pending, then
 * invalid (descending is the reverse). Unknown statuses go last in both directions.
 */
object ComplianceOrder {
    private val rank = mapOf("valid" to 0, "pending" to 1, "invalid" to 2)

    /** Sorts [items] by their status; ties keep the incoming order (the list is already sorted by date). */
    fun <T> sort(items: List<T>, ascending: Boolean, statusOf: (T) -> String?): List<T> {
        val known = items.filter { rank.containsKey(statusOf(it)) }
        val unknown = items.filterNot { rank.containsKey(statusOf(it)) }
        val byRank = compareBy<T> { rank.getValue(statusOf(it)!!) }
        return known.sortedWith(if (ascending) byRank else byRank.reversed()) + unknown
    }
}
