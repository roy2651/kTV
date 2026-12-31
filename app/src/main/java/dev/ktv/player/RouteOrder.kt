package dev.ktv.player

/** Keep circular fallback order for ties, but defer recently failed routes. */
class RouteOrder(count: Int, start: Int, cooling: Set<Int> = emptySet(), score: (Int) -> Int = { 0 }) {
    init { require(count > 0) }
    private val ranked = List(count) { (start.mod(count) + it) % count }
        .sortedWith(compareBy<Int> { it in cooling }.thenByDescending(score))
    private var cursor = 0
    val index get() = ranked[cursor]

    fun advance(): Boolean {
        if (cursor == ranked.lastIndex) return false
        cursor++
        return true
    }
}
