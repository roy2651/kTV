package dev.ktv

import android.content.Context
import android.os.Looper
import dev.ktv.data.Channel
import dev.ktv.data.Sources
import dev.ktv.data.Subscription
import dev.ktv.data.SubscriptionStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SourcesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(condition())
    }

    private fun withSources(mode: Sources.Mode, block: (Sources) -> Unit) {
        app.getSharedPreferences("viewing", Context.MODE_PRIVATE).edit().putString("mode", mode.name).apply()
        val sources = Sources(app, {}, {})
        try {
            sources.open()
            await { sources.loaded }
            block(sources)
        } finally {
            sources.close()
        }
    }

    @Test fun bundledTelecomCatalogIsCompleteAndNotMixedIntoPersonalMode() {
        withSources(Sources.Mode.FIXED) { sources ->
            val lan = sources.homeNetwork
            assertEquals(51, lan.size)
            assertEquals(18, lan.count { it.group == "央视" })
            assertEquals(33, lan.count { it.group == "卫视" })
            assertEquals(51, lan.map { it.routes.single() }.distinct().size)
            assertTrue(lan.all { it.routes.single().startsWith("rtp://239.49.") })
            assertEquals(1, sources.channels.count { it.name == "浙江卫视" })
            assertTrue(sources.channels.first { it.name == "浙江卫视" }.routes.size >= 3)
            sources.edit(0) { Subscription(listOf(Channel("本地", "测试", listOf("http://localhost/demo")))) }
            await { sources.mode == Sources.Mode.PERSONAL }
            assertTrue(sources.homeNetwork.isEmpty())
        }
    }

    @Test fun missingPersonalListNeverReenablesCommunityMode() {
        SubscriptionStore(app).clear()
        withSources(Sources.Mode.PERSONAL) { sources ->
            assertEquals(Sources.Mode.FIXED, sources.mode)
            assertTrue(sources.channels.isNotEmpty())
        }
    }

    @Test fun deletingHiddenPersonalListLeavesFixedModeAlone() {
        File(app.filesDir, "playlist.cache").writeText("42\n\n新闻,http://localhost/news")
        withSources(Sources.Mode.FIXED) { sources ->
            assertTrue(sources.hasPersonal)
            sources.edit(0) { clear() }
            await { !sources.hasPersonal }
            assertEquals(Sources.Mode.FIXED, sources.mode)
        }
    }

    @Test fun importWinsWhenAnAutomaticRefreshIsAlreadyRunning() {
        withSources(Sources.Mode.FIXED) { sources ->
            val channel = Channel("测试", "本地", listOf("http://localhost/demo"))
            val imported = Subscription(listOf(channel))
            // Use a real pending network operation, not a synthetic empty refresh.
            sources.edit(0) { imported.copy(url = "http://127.0.0.1:1/list") }
            await { sources.hasPersonal }
            sources.start()
            sources.update(0)
            assertEquals("更新中", sources.state(0))
            // No idle between these operations, so the refresh is still pending on the main thread.
            sources.edit(0) { imported }
            await { sources.subscriptions[0] == imported }
            assertEquals(Sources.Mode.PERSONAL, sources.mode)
            assertEquals(listOf(channel), sources.channels)
        }
    }

    @Test fun readsLegacyAndNewCacheAndKeepsModePrivateWhenAllDisabled() {
        File(app.filesDir, "playlist.cache").writeText("10\n\n台一,http://localhost/a")
        File(app.filesDir, "playlist-1.cache").writeText("20\n\n台一,http://localhost/b\n台二,http://localhost/c")
        withSources(Sources.Mode.PERSONAL) { s ->
            assertEquals(2, s.subscriptions.size)
            assertEquals(2, s.freeSlot)
            assertEquals(listOf("http://localhost/a", "http://localhost/b"), s.channels.first().routes)
            s.setEnabled(1, false)
            assertEquals(1, s.channels.size)
        }
        withSources(Sources.Mode.PERSONAL) { s ->
            assertFalse(s.enabled(1))
            s.setEnabled(0, false)
            assertEquals(Sources.Mode.FIXED, s.mode)
            s.setEnabled(1, true)
            assertEquals(Sources.Mode.PERSONAL, s.mode)
            s.edit(1) { clear() }
            await { 1 !in s.subscriptions }
            assertEquals(Sources.Mode.FIXED, s.mode)
            assertEquals(1, s.freeSlot)
            assertTrue(File(app.filesDir, "playlist.cache").exists())
        }
    }

    @Test fun legacyBackupAndNextSlotsCanCoexistAtCapacity() {
        for (slot in 0 until Sources.LIMIT) {
            val name = if (slot == 0) "playlist.cache.bak" else "playlist-$slot.cache"
            File(app.filesDir, name).writeText("10\n\n测试$slot,http://localhost/$slot")
        }
        withSources(Sources.Mode.PERSONAL) { s ->
            assertNull(s.freeSlot)
            assertEquals(Sources.LIMIT, s.channels.size)
            s.setEnabled(0, false)
            assertNull(s.freeSlot)
            assertEquals(Sources.LIMIT - 1, s.channels.size)
        }
    }

    @Test fun separateCachesSwitchIndependentlyAndPersistIntervals() {
        File(app.filesDir, "community.cache").writeText("1\nhttps://example.org/one\n卫视,#genre#\n" +
            (1..3).joinToString("\n") { "甲$it,https://example.org/$it.m3u8" })
        File(app.filesDir, "directory.cache").writeText("2\nhttps://example.org/two\n" +
            (1..3).joinToString("\n") { "乙$it,https://example.org/b$it.m3u8" })
        withSources(Sources.Mode.ALL) { s ->
            assertEquals(3, s.channels.count { it.name.startsWith("甲") })
            s.setProvider(0, false)
            assertEquals(0, s.channels.count { it.name.startsWith("甲") })
            assertEquals(3, s.channels.count { it.name.startsWith("乙") })
            s.setInterval(1)
            assertThrows(IllegalArgumentException::class.java) { s.setInterval(0) }
            s.choose(Sources.Mode.FIXED)
            assertFalse(s.channels.any { it.name.startsWith("乙") })
        }
        withSources(Sources.Mode.ALL) { s ->
            assertEquals(1, s.hours)
            assertFalse(s.providerEnabled(0))
            assertTrue(s.providerEnabled(1))
            assertTrue(Subscription(url="https://example.org").needsRefresh(3_600_000L, s.hours * 3_600_000L))
        }
    }

    @Test fun resumeUsesRemainingTimeAndStopCancelsPendingTimer() {
        var now = 3600000L
        app.getSharedPreferences("viewing", Context.MODE_PRIVATE).edit()
            .putString("mode", "PERSONAL").putInt("updateHours", 1).apply()
        File(app.filesDir, "playlist.cache").writeText("10000\nhttp://127.0.0.1:1/list\n台一,http://localhost/a")
        var starts = 0
        val sources = Sources(app, { if (!it) starts++ }, {}, { now })
        val main = shadowOf(Looper.getMainLooper())
        try {
            sources.open()
            await { sources.loaded }
            sources.start()
            sources.stop()
            now += 5000
            main.idleFor(java.time.Duration.ofSeconds(10))
            assertEquals(0, starts)
            sources.start()
            main.idleFor(java.time.Duration.ofSeconds(4))
            assertEquals(0, starts)
            now += 5000
            main.idleFor(java.time.Duration.ofSeconds(1))
            assertEquals(1, starts)
        } finally { sources.close() }
    }
}
