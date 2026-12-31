package dev.ktv

import android.content.Context
import dev.ktv.data.Channel
import dev.ktv.player.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RouteHistoryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val http = "https://example.org/live.m3u8?token=private"
    private val lan = "rtp://239.49.8.20:9618"
    private val channel = Channel("浙江卫视", "卫视", listOf(http, lan))

    @Test fun usesSpeedStabilityAndQualityWithoutReorderingTheList() {
        val history = RouteHistory(app)
        history.record(http, Outcome.STABLE, 350, 1080)
        history.record(lan, Outcome.FRAME, 100, 2160)
        assertEquals(0, history.order(channel).index)
        history.record(lan, Outcome.STABLE, 2500, 2160)
        assertEquals(0, history.order(channel).index)
        history.highBitrate = true
        assertEquals(1, RouteHistory(app).order(channel).index)
        history.record(lan, Outcome.STABLE, 2500, 2160, stalls = 3)
        assertEquals(0, history.order(channel).index)
        assertEquals(listOf(http, lan), channel.routes)
    }

    @Test fun recentFailureDefersPreferredTypeButNeverOverridesManualSelection() {
        var now = 100_000L
        val history = RouteHistory(app) { now }
        history.mode = RouteMode.IPTV
        assertEquals(1, history.order(channel).index)
        history.record(lan, Outcome.TIMEOUT)
        val order = RouteHistory(app) { now }.order(channel)
        assertEquals(0, order.index)
        assertTrue(order.advance())
        assertEquals(1, order.index)
        assertFalse(order.advance())
        assertEquals(1, history.order(channel, 1).index)
        now += 120_000
        assertEquals(1, history.order(channel).index)
        history.mode = RouteMode.INTERNET
        assertEquals(0, history.order(channel).index)
    }

    @Test fun onlyKeepsBoundedLocalMeasurementsWithoutUrls() {
        var time = 1_000_000L
        val history = RouteHistory(app) { time }
        repeat(265) {
            history.record(http + it, Outcome.STABLE, 300, 2160)
            time++
        }
        val data = app.getSharedPreferences("routeHistory", Context.MODE_PRIVATE)
        assertEquals(256, data.all.size)
        assertFalse(data.all.toString().contains("private"))
        assertNull(history.lookup(http + 1))
        assertEquals(2160, history.lookup(http + 264)?.height)
        time += 8 * 24 * 3600 * 1000L
        assertNull(RouteHistory(app) { time }.lookup(http + 264))
        assertTrue(data.all.isEmpty())
    }

    @Test fun diagnosticOnlyUsesExpectedBundledGroups() {
        val candidates = listOf(channel, channel.copy(name = "江苏卫视", routes = listOf(lan)),
            channel.copy(name = "CCTV-1", routes = listOf(lan)), channel.copy(name = "其他", routes = listOf(lan)))
        assertEquals(listOf("CCTV-1", "江苏卫视"), HomeProbe.targets(candidates).map { it.name })
    }
}
