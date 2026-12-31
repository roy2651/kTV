package dev.ktv

import dev.ktv.data.SubscriptionStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubscriptionTest {
    private fun respond(responses: List<String>, exercise: (String) -> Unit) {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                responses.forEach { response ->
                    server.accept().use { client ->
                        val reader = client.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* skip request */ }
                        val bytes = response.toByteArray()
                        client.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                        }
                    }
                }
            }
            val url = "http://127.0.0.1:${server.localPort}/list"
            exercise(url)
            responder.join(2000)
        }
    }

    @Test fun invalidUpdateLeavesLastGoodCacheIntact() {
        val store = SubscriptionStore(RuntimeEnvironment.getApplication())
        respond(listOf("体育,http://localhost/first.m3u8", "<html>unavailable</html>",
            "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,")) { url ->
            val first = store.fetch(url)
            assertThrows(IllegalArgumentException::class.java) { store.fetch(url) }
            assertThrows(IllegalArgumentException::class.java) { store.fetch(url) }
            assertEquals(first.updatedAt, store.read().updatedAt)
            assertEquals("体育", store.read().channels.single().name)
            store.clear()
            assertTrue(store.read().channels.isEmpty())
        }
    }

    @Test fun restoresLegacyAtomicBackupWhenInterruptedBeforeCreatingBaseFile() {
        val app = RuntimeEnvironment.getApplication()
        val store = SubscriptionStore(app)
        store.clear()
        File(app.filesDir, "playlist.cache.bak").writeText("42\n\n新闻,http://localhost/news")
        val restored = store.read()
        assertEquals(42L, restored.updatedAt)
        assertEquals("新闻", restored.channels.single().name)
    }

    @Test fun communityUpdatesAndDeletionDoNotOverwriteTheOtherList() {
        val app = RuntimeEnvironment.getApplication()
        val personal = SubscriptionStore(app)
        val online = SubscriptionStore(app, online = true)
        val valid = "卫视频道,#genre#\n" + (1..3).joinToString("\n") { "频道$it,https://example.org/$it.m3u8" }
        respond(listOf("本地,http://localhost/a", valid, "更新时间,#genre#\n推广,https://example.org/v.mp4")) { url ->
            val original = personal.fetch(url)
            val updated = online.fetch(url)
            assertEquals(3, updated.channels.size)
            assertThrows(IllegalArgumentException::class.java) { online.fetch(url) }
            assertEquals(updated, SubscriptionStore(app, online = true).read())
            assertEquals(original, personal.read())
            personal.clear()
            assertEquals(updated, online.read())
        }
    }

    @Test fun cancelledRefreshCannotWriteOverAnotherSlotOrBringBackDeletedData() {
        val app = RuntimeEnvironment.getApplication()
        val legacy = SubscriptionStore(app)
        val other = SubscriptionStore(app, slot = 1)
        respond(listOf("旧版,http://localhost/old", "新增,http://localhost/new", "过时,http://localhost/late")) { url ->
            val keep = legacy.fetch(url)
            val second = other.fetch(url)
            other.clear()
            assertThrows(java.io.IOException::class.java) { other.fetch(url, second) { false } }
            assertTrue(other.read().channels.isEmpty())
            assertEquals(keep, legacy.read())
        }
    }

    @Test fun protectAgainstShrinkageAcrossCommunityMirrorsAndPersonalRefreshes() {
        val app = RuntimeEnvironment.getApplication()
        fun stations(n: Int) = "卫视频道,#genre#\n" +
            (1..n).joinToString("\n") { "频道$it,https://example.org/$it.m3u8" }
        for (online in listOf(true, false)) {
            val store = SubscriptionStore(app, online)
            respond(listOf(stations(20), stations(10), stations(11))) { url ->
                val previous = store.fetch(url)
                val cached = if (online) previous.copy(url = "https://other.example.org") else previous
                assertThrows(dev.ktv.data.ShrunkPlaylist::class.java) { store.fetch(url, cached) }
                assertEquals(previous, store.read())
                assertEquals(11, store.fetch(url, previous).channels.size)
            }
        }
    }
}
