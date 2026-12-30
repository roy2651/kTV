package dev.ktv

import dev.ktv.data.Playlist
import dev.ktv.data.Subscription
import org.junit.Assert.*
import org.junit.Test

class PlaylistTest {
    @Test fun requiresActualMediaOrVariantForHls() {
        val url = "https://tv.example.org/live/index.m3u8"
        val media = "#EXTM3U\n#EXT-X-TARGETDURATION:8\n#EXTINF:7.5,\n"
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3500000\n"
        for (body in listOf(media, master, "#EXT-X-VERSION:3", media + "file:///tmp/local.ts")) {
            assertTrue(Playlist.parse(body, url).isEmpty())
        }
        assertTrue(Playlist.parse(media + "segment.ts", url).single().hls)
        assertTrue(Playlist.parse(master + "../sd/index.m3u8", url).single().hls)
    }

    @Test fun bareHttpUrlCanContainCommas() {
        val url = "https://tv.example.org/live.m3u8?channels=one,two"
        assertEquals(url, Playlist.parse(url).single().routes.single())
    }

    @Test fun ignoresDirectivesAndCombinesDuplicateNamesInOrder() {
        val text = """
            #EXTM3U
            #EXTINF:-1 group-title="赛事,直播",A, B
            #EXTVLCOPT:http-referrer=ignored
            https://example.org/one
            #EXTINF:-1,A, B
            https://example.org/one
            #EXTINF:-1,A, B
            https://example.org/two?q=1,2
        """.trimIndent()
        val channel = Playlist.parse("\uFEFF$text").single()
        assertEquals("A, B", channel.name)
        assertEquals("赛事,直播", channel.group)
        assertEquals(listOf("https://example.org/one", "https://example.org/two?q=1,2"), channel.routes)
    }

    @Test fun acceptsTxtAndRejectsNonHttp() {
        val list = Playlist.parse("体育,#genre#\n球赛,http://[::1]:8080/live\nB,file:///data/1\nC,javascript:alert(1)")
        assertEquals("体育", list.single().group)
        assertFalse(Playlist.isHttpUrl("https://user:pass@example.org/path"))
        assertTrue(Playlist.parse("<html>\nhttps://example.org/page\n</html>").isEmpty())
    }

    @Test fun hlsManifestsDoNotExposeSegmentsAsChannels() {
        val hls = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nhttps://example.org/1.ts"
        val url = "https://example.org/main.m3u8"
        assertEquals(listOf(url), Playlist.parse(hls, url).single().routes)
        assertTrue(Playlist.parse(hls).isEmpty())
    }

    @Test fun refreshOnlyNetworkSubscriptionsAfterSixHours() {
        val sixHours = 21_600_000L
        val subscription = Subscription(url = "https://example.org/list", updatedAt = 1L)
        assertFalse(subscription.needsRefresh(sixHours))
        assertTrue(subscription.needsRefresh(sixHours + 1))
        assertFalse(Subscription().needsRefresh(sixHours + 1))
    }
}
