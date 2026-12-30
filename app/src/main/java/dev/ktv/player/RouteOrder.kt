package dev.ktv.player

/** An explicit choice wins. Automatic selection defers recently failed routes. */
class RouteOrder(count: Int, start: Int, cooling: Set<Int> = emptySet()) {
    init { require(count > 0) }
    private val ranked = List(count) { (start.mod(count) + it) % count }
        .sortedBy { it in cooling }
    private var cursor = 0
    val index get() = ranked[cursor]

    fun advance(): Boolean {
        if (cursor == ranked.lastIndex) return false
        cursor++
        return true
    }
}
