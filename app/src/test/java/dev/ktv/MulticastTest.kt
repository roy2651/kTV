package dev.ktv

import dev.ktv.data.Channel
import dev.ktv.data.ChannelGroup
import dev.ktv.data.Catalog
import dev.ktv.data.Playlist
import dev.ktv.player.TransportPayload
import org.junit.Assert.*
import org.junit.Test

class MulticastTest {
    @Test fun onlyExplicitGroupImportsAcceptLocalMulticast() {
        val text = "#EXTM3U\n#EXTINF:-1,CCTV1\nrtp://@239.49.8.19:9614\n"
        assertTrue(Playlist.parse(text).isEmpty())
        assertEquals("rtp://239.49.8.19:9614",
            Playlist.parse(text, multicast = true).single().routes.single())
        assertTrue(Playlist.isMulticast("udp://239.1.2.3:6000"))
        for (invalid in listOf("239.0.0.256:15", "239.1.2.3:0", "239.1.2.3:65536",
            "127.0.0.1:8000", "example.org:8000", "239.1.1.1:2/other", "239.1.01.1:81")) {
            assertFalse(Playlist.isMulticast("rtp://$invalid"))
        }
    }

    @Test fun rawTransportAndRtpHaveTheSamePayload() {
        val parser = TransportPayload()
        val raw = ByteArray(7 * 188) { if (it % 188 == 0) 0x47 else 0 }
        assertTrue(parser.parse(raw, raw.size))
        assertEquals(0, parser.start)
        assertEquals(raw.size, parser.end)
        val simple = byteArrayOf(0x80.toByte(), 33) + ByteArray(10) + raw
        assertTrue(parser.parse(simple, simple.size))
        assertEquals(12, parser.start)
        assertArrayEquals(raw, simple.copyOfRange(parser.start, parser.end))
        val optional = byteArrayOf(0xb1.toByte(), 33) + ByteArray(14) +
            byteArrayOf(1, 2, 0, 1) + ByteArray(4) + raw + byteArrayOf(0, 2)
        assertTrue(parser.parse(optional, optional.size))
        assertArrayEquals(raw, optional.copyOfRange(parser.start, parser.end))
        assertFalse(parser.parse(optional, 4))
        optional[18] = -1
        assertFalse(parser.parse(optional, optional.size))
        assertFalse(parser.parse(raw, raw.size-1))
        raw[188] = 3
        assertFalse(parser.parse(raw, raw.size))
    }

    @Test fun groupSeparatesMulticastFromInternetFallbacks() {
        val lan = Channel("CCTV-1", "央视", listOf("rtp://239.49.8.19:9614"))
        val net = Channel("CCTV1", "综合", listOf("https://example.org/one.m3u8"))
        val channels = Catalog.home(emptyList(), listOf(net), listOf(lan))
        assertEquals(net.routes + lan.routes, channels.single().routes)
        val groups = ChannelGroup.build(channels, emptySet(), listOf(lan))
        assertEquals(listOf(lan), groups.single { it.key == ChannelGroup.TELECOM }.items)
        assertEquals(channels, groups.single { it.name == "央视" }.items)
    }
}
