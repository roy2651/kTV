package dev.ktv.player

/** Bounded traversal. A broken subscription should never trigger an infinite retry loop. */
class RouteOrder(private val count: Int, start: Int) {
    init { require(count > 0) }
    var index = start.mod(count)
        private set
    private var remaining = count - 1

    fun advance(): Boolean {
        if (remaining == 0) return false
        remaining--
        index = (index + 1) % count
        return true
    }
}
