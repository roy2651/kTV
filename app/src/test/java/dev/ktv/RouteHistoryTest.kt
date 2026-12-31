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

    @Test fun remembersFiveIndependentAttemptsAndExtendsCooldown() {
        var now = 15_000L
        val h = RouteHistory(app) { now }
        h.mode = RouteMode.IPTV
        repeat(4) { h.record(lan, Outcome.STABLE, 120, 2160) }
        h.record(lan, Outcome.FRAME)
        h.record(lan, Outcome.STALL, newAttempt = false)
        h.record(lan, Outcome.INPUT, newAttempt = false)
        assertTrue(h.describe(lan).contains("4/5"))
        h.record(lan, Outcome.TIMEOUT)
        val loaded = RouteHistory(app) { now }
        assertTrue(loaded.describe(lan).contains("3/5"))
        now += 121_000
        assertEquals(0, loaded.order(channel).index)
        assertEquals(1, loaded.order(channel, manual = 1).index)
        now += 480_000
        assertEquals(1, loaded.order(channel).index)
    }

    @Test fun failuresInfluenceNextSelectionEvenAfterOneGoodFrame() {
        val h = RouteHistory(app)
        repeat(3) { h.record(http, Outcome.TIMEOUT) }
        h.record(http, Outcome.FRAME, 20)
        h.record(lan, Outcome.FRAME, 350)
        assertEquals(1, h.order(channel).index)
        assertTrue(h.playable(channel))
        h.record(lan, Outcome.OUTPUT)
        h.record(http, Outcome.INPUT)
        assertFalse(h.playable(channel))
        assertEquals(1, h.order(channel, 1).index)
        assertFalse(h.failures(listOf(channel)).joinToString().contains("private"))
        assertEquals(2, h.failures(listOf(channel)).size)
    }

    @Test fun oldMeasurementSurvivesUpgradeAndExpiry() {
        var now = 1000L
        val h = RouteHistory(app) { now }
        h.record(http, Outcome.FRAME, 123)
        val db = app.getSharedPreferences("routeHistory", Context.MODE_PRIVATE)
        db.edit().putString(db.all.keys.single(), "1000,STABLE,151,2160,0").apply()
        val upgraded = RouteHistory(app) { now }
        assertEquals(151L, upgraded.lookup(http)?.firstMs)
        assertTrue(upgraded.playable(channel))
        now += 8 * 24 * 3600 * 1000L
        assertFalse(upgraded.playable(channel))
    }

    @Test fun networkFailureOnExplicitRetryDoesNotRemoveDecoderIsolation() {
        val h = RouteHistory(app)
        h.record(http, Outcome.OUTPUT)
        repeat(6) { h.record(http, Outcome.TIMEOUT) }
        val afterRestart = RouteHistory(app)
        assertTrue(afterRestart.isolated(http))
        assertEquals(1, afterRestart.order(channel).index)
        assertEquals(0, afterRestart.order(channel, 0).index)
        afterRestart.record(http, Outcome.FRAME)
        assertFalse(afterRestart.isolated(http))
    }

    @Test fun onlyAllFailedRoutesCountAndNetworkResetPreservesIsolation() {
        val history = RouteHistory(app)
        repeat(2) { history.record(http, Outcome.TIMEOUT) }
        assertFalse(history.suspect(channel))
        history.record(lan, Outcome.INPUT)
        assertFalse(history.suspect(channel))
        history.record(lan, Outcome.OUTPUT)
        assertTrue(history.suspect(channel))
        history.clearNetworkFailures(channel)
        val restored = RouteHistory(app)
        assertTrue(restored.isolated(lan))
        assertNull(restored.lookup(http))
        assertFalse(restored.suspect(channel))
        restored.record(http, Outcome.STABLE)
        assertFalse(restored.suspect(channel))
    }

    @Test fun oldAliasDoesNotLoseSafetyLatch() {
        val prefs = app.getSharedPreferences("viewing", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("blocked/stream/CCTV5高清", true).apply()
        RouteHistory(app)
        assertTrue(prefs.getBoolean("blocked/stream/CCTV-5", false))
        assertFalse(prefs.contains("blocked/stream/CCTV5高清"))
    }
}
