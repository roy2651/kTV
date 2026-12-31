package dev.ktv

import android.content.Context
import dev.ktv.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuideTest {
    private val now = Instant.parse("2026-12-31T04:15:00Z").toEpochMilli()
    private val station = Channel("CCTV-5+", "央视", listOf("http://example.org/video"))
    private val xml = """
        <tv>
          <channel id="sport"><display-name>CCTV5PLUS</display-name></channel>
          <programme channel="sport" start="20261231043000Z" stop="20261231050000 +0000"><title>下一档</title></programme>
          <programme channel="sport" start="20261231120000 +0800" stop="202612311230 +08:00"><title>甲 &amp; 乙</title></programme>
          <programme channel="sport" start="bad" stop="20261231133000 +0800"><title>错误时间</title></programme>
          <programme channel="sport" start="20261231110000 +0800" stop="20261231100000 +0800"><title>无效</title></programme>
          <programme channel="sport" start="20261231120000 +0800" stop="202612311230 +08:00"><title>重复</title></programme>
        </tv>
    """.trimIndent()
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun offsetsOrderingGapsDuplicatesAndExactEndTimes() {
        val guide = XmlGuide(now).read(xml.byteInputStream())
        assertEquals(2, guide.schedule(station).size)
        val show = requireNotNull(guide.current(station, now))
        assertEquals("甲 & 乙", show.title)
        assertEquals(50, show.progress(now))
        assertEquals("12/31 12:00", Guide.clock(show.start, true))
        assertEquals(guide.next(station, now), guide.current(station, show.stop))
        assertNull(guide.current(station, show.start - 1))
        assertNull(guide.current(station.copy(name = "CCTV-5"), now))
    }

    @Test fun playlistMetadataSurvivesMergingAndMatchesByIdThenName() {
        val text = """
            #EXTM3U
            #EXTINF:-1 tvg-id="sport" tvg-name="体育" group-title="测试",频道甲
            https://example.org/first
            #EXTINF:-1 tvg-id="missing" tvg-name="CCTV-5+" group-title="测试",频道乙
            https://example.org/second
        """.trimIndent()
        val merged = Catalog.home(Playlist.parse(text), listOf(station.copy(name = "频道甲")))
        assertEquals("sport", merged[0].guideId)
        assertEquals("体育", merged[0].guideName)
        assertEquals(2, merged[0].routes.size)
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(xml.toByteArray()) }
        val guide = XmlGuide(now).read(compressed.toByteArray().inputStream())
        for (row in merged) assertEquals("甲 & 乙", guide.current(row, now)?.title)
    }

    @Test fun refusesEmptyExpiredBrokenAndUnboundedInputs() {
        for (document in listOf("<tv/>", "<html>unexpected</html>", xml.dropLast(6),
            xml.replace("20261231", "20241231"), "<!DOCTYPE tv [<!ENTITY demo 'text'>]>$xml")) {
            assertThrows(document.take(38) + document.takeLast(12), Exception::class.java) { XmlGuide(now).read(document.byteInputStream()) }
        }
        assertThrows(IOException::class.java) { Limit(ByteArray(30).inputStream(), 24).readBytes() }
        assertThrows(IOException::class.java) { Limit(ByteArray(4).inputStream(), 4, timeoutMs = 0).read() }
        assertEquals(24, Limit(ByteArray(24).inputStream(), 24).readBytes().size)
    }

    @Test fun cacheRestoresAliasesAndNeverMixesFeedUrls() {
        val cache = GuideCache(app.cacheDir)
        val url = "https://example.org/file?key=private"
        cache.save(url, now, XmlGuide(now).read(xml.byteInputStream()))
        assertNull(cache.load("https://example.org/another"))
        val saved = requireNotNull(cache.load(url))
        assertEquals(now, saved.first)
        assertEquals("甲 & 乙", saved.second.current(station, now)?.title)
        val file = app.cacheDir.resolve("programmes.bin")
        assertFalse(file.readBytes().decodeToString().contains("private"))
        file.writeBytes(file.readBytes().copyOf(39))
        assertNull(cache.load(url))
    }

    @Test fun crossMidnightUsesBeijingTimeForBothDates() {
        val start = Instant.parse("2026-12-31T15:45:00Z").toEpochMilli()
        val stop = Instant.parse("2026-12-31T16:15:00Z").toEpochMilli()
        assertEquals("12/31 23:45", Guide.clock(start, true))
        assertEquals("01/01 00:15", Guide.clock(stop, true))
    }

    @Test fun noDefaultGuideTrafficInPrivateModes() {
        val store = GuideStore(app) {}
        store.sync(Sources.Mode.PERSONAL)
        assertEquals("", store.url)
        store.sync(Sources.Mode.FIXED)
        assertEquals("", store.url)
        store.configure("", false)
        store.sync(Sources.Mode.ALL)
        assertEquals("", store.url)
        store.stop()
    }

    @Test fun historyIsBoundedDeduplicatedAndFilteredByAvailableChannels() {
        val prefs = app.getSharedPreferences("history-test", Context.MODE_PRIVATE)
        val recent = RecentlyWatched(prefs)
        val stations = List(24) { station.copy(name = "频道$it") }
        stations.forEach(recent::watched)
        recent.watched(stations[8])
        assertEquals(20, recent.ids.size)
        assertEquals(20, recent.ids.distinct().size)
        val restored = RecentlyWatched(prefs)
        assertEquals(stations[8].id, restored.ids.first())
        val groups = ChannelGroup.build(stations.take(10), emptySet(), emptyList(), restored.ids)
        assertEquals(stations[8], groups.single { it.key == ChannelGroup.RECENT }.items.first())
        assertFalse(stations[0].id in restored.ids)
        restored.clear()
        assertTrue(RecentlyWatched(prefs).ids.isEmpty())
    }
}
