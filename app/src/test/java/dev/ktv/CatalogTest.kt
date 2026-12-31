package dev.ktv

import dev.ktv.data.Catalog
import dev.ktv.data.Playlist
import dev.ktv.player.RouteOrder
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    @Test fun idsSurviveSourceChangesWhilePreservingUserLabels() {
        val fixed = Playlist.parse("CCTV-1,https://tv.example.org/news")
        val personal = Playlist.parse("cctv1,https://example.org/home")
        val merged = Catalog.merge(personal, fixed).single()
        assertEquals("cctv1", merged.name)
        assertEquals(fixed.single().id, merged.id)
        assertEquals(merged.id, Catalog.canonicalId("stream/CCTV1"))
        assertEquals("stream/CCTV-5+", Catalog.canonicalId("stream/CCTV5PLUS"))
        assertNotEquals(Catalog.canonicalId("stream/CCTV5"), Catalog.canonicalId("stream/CCTV5+"))
    }

    @Test fun dropsPromotionsAndLocalTargetsButPreservesPersonalLanRoutes() {
        val web = Catalog.online("""
            央视频道,#genre#
            CCTV1,https://tv.example.org/a.m3u8
            CCTV5+,https://tv.example.org/b.m3u8?sig=demo
            CCTV5,http://tv.example.org/c.m3u8
            推广,https://tv.example.org/video.mp4
            伪频道,http://127.0.0.1:8181/private.m3u8
            内网,http://server.local/live.m3u8
            更新时间,#genre#
            12:00,https://tv.example.org/other.m3u8
        """.trimIndent())
        assertEquals(listOf("CCTV-1", "CCTV-5+", "CCTV-5"), web.map { it.name })
        val mine = Playlist.parse("CCTV1,http://192.168.1.1/home")
        val fixed = Playlist.parse("CCTV-1,https://tv.example.org/a.m3u8")
        val result = Catalog.merge(mine, fixed, web)
        assertEquals(3, result.size)
        assertEquals(mine.first().id, result.first().id)
        assertEquals(listOf("http://192.168.1.1/home","https://tv.example.org/a.m3u8"),result.first().routes)
    }

    @Test fun nationalChannelsPrecedeLocalOnesButKeepPersonalOrder() {
        val own = Playlist.parse("我的新闻,https://example.org/home")
        val fixed = Playlist.parse("地方,#genre#\n社区台,https://example.org/tv\n央视,#genre#\nCCTV1,https://example.org/a")
        val online = Playlist.parse("体育,#genre#\nCCTV-5,https://example.org/b\n江苏卫视,https://example.org/c")
        assertEquals(listOf("我的新闻", "CCTV1", "CCTV-5", "江苏卫视", "社区台"),
            Catalog.home(own, fixed, online).map { it.name })
    }

    @Test fun rejectsIncompleteOrEmptyUpdates() {
        listOf("<html>unavailable</html>", "更新时间,#genre#\n广告,http://example.org/a.mp4",
            "卫视,#genre#\n新闻,http://example.org/a.m3u8").forEach {
            assertThrows(IllegalArgumentException::class.java) { Catalog.online(it) }
        }
    }

    @Test fun defersRecentFailuresWithoutSkippingFallbacksOrLooping() {
        val order = RouteOrder(4, 2, setOf(2, 0))
        val tried = mutableListOf(order.index)
        while (order.advance()) tried.add(order.index)
        assertEquals(listOf(3, 1, 2, 0), tried)
        assertFalse(order.advance())
    }

    @Test fun commonAliasesMergeButEditionsRemainDistinct() {
        for (name in listOf("CCTV５＋", "CCTV5＋", "央视05体育赛事", "CCTV-5PLUS高清", "中央5+ 体育赛事"))
            assertEquals("CCTV-5+", Catalog.key(name))
        assertEquals("CCTV-5", Catalog.key("CCTV-5体育 HD"))
        assertEquals("北京卫视", Catalog.key("BRTV 北京卫视 (1080p)"))
        assertEquals("江苏卫视", Catalog.key("江苏卫视高清"))
        assertNotEquals(Catalog.key("CCTV-4 Asia"), Catalog.key("CCTV-4 Europe"))
        assertNotEquals(Catalog.key("CCTV4K"), Catalog.key("CCTV-4"))
        assertNotEquals(Catalog.key("CCTV-16"), Catalog.key("CCTV-16 4K"))
    }

    @Test fun secondaryAcceptsM3uAndNormalizedFallback() {
        val text = "#EXTM3U\n#EXTINF:-1,Hunan TV (720p)\nhttps://tv.example.org/a.m3u8\n" +
            "#EXTINF:-1,CCTV5+\nhttps://tv.example.org/b.m3u8\n#EXTINF:-1,Local\nhttps://tv.example.org/c.m3u8"
        val baseline = Catalog.online(text, secondary = true)
        assertEquals(listOf("卫视","央视","地方"), baseline.map { it.group })
        assertEquals(baseline, Catalog.online("地方,#genre#\n湖南卫视,https://tv.example.org/a.m3u8\n" +
            "CCTV-5+,https://tv.example.org/b.m3u8\nLocal,https://tv.example.org/c.m3u8", true))
    }
}
