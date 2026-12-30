package dev.ktv

import dev.ktv.player.RouteOrder
import org.junit.Assert.*
import org.junit.Test

class RouteOrderTest {
    @Test fun wrapsOnceAndStops() {
        val order = RouteOrder(3, -1)
        val tried = mutableListOf(order.index)
        while (order.advance()) tried.add(order.index)
        assertEquals(listOf(2, 0, 1), tried)
        assertFalse(order.advance())
        assertFalse(RouteOrder(1, 7).advance())
    }
}
