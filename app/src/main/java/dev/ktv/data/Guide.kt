package dev.ktv.data

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

internal data class Programme(val start: Long, val stop: Long, val title: String) {
    fun progress(time: Long) = ((time - start) * 100 / (stop - start)).coerceIn(0, 100).toInt()
}

internal class Guide(
    val rows: Map<String, List<Programme>> = emptyMap(),
    val aliases: Map<String, String> = emptyMap()
) {
    fun schedule(channel: Channel): List<Programme> {
        for (candidate in listOfNotNull(channel.guideId, channel.guideName, channel.name)) {
            val id = key(candidate)
            rows[id]?.let { return it }
            aliases[id]?.let { rows[it] }?.let { return it }
        }
        return emptyList()
    }

    fun current(channel: Channel, time: Long) =
        schedule(channel).lastOrNull { time >= it.start && time < it.stop }

    fun next(channel: Channel, time: Long) = schedule(channel).firstOrNull { it.start > time }

    companion object {
        fun key(text: String) = Catalog.key(text.trim()).uppercase(Locale.ROOT)
        private fun formatter(pattern: String) = SimpleDateFormat(pattern, Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        }
        private val shortTime = formatter("HH:mm")
        private val dated = formatter("MM/dd HH:mm")
        @Synchronized
        fun clock(time: Long, day: Boolean = false) = (if (day) dated else shortTime).format(Date(time))
    }
}

/** Streaming XMLTV import. Keep only a short window and reject oversized or incomplete guides. */
internal class XmlGuide(private val now: Long) {
    private val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply { isLenient = false }
    private val pattern = Regex("""(\d{4})(\d\d)(\d\d)(\d\d)(\d\d)(\d\d)?(?:\s*(Z|[+-]\d\d:?\d\d))?""")

    private fun timestamp(raw: String?): Long? {
        val parts = raw?.let { pattern.matchEntire(it.trim()) }?.groupValues ?: return null
        val zone = parts[7].replace(":", "")
        var offset = 0
        if (zone.length == 5) {
            val h = zone.substring(1, 3).toInt()
            val m = zone.substring(3).toInt()
            if (h > 23 || m > 59) return null
            offset = (h * 60 + m) * if (zone[0] == '-') -1 else 1
        }
        calendar.clear()
        calendar.set(parts[1].toInt(), parts[2].toInt() - 1, parts[3].toInt(), parts[4].toInt(),
            parts[5].toInt(), parts[6].toIntOrNull() ?: 0)
        return try { calendar.timeInMillis - offset * 60_000L } catch (_: IllegalArgumentException) { null }
    }

    fun read(input: InputStream): Guide {
        val raw = BufferedInputStream(Limit(input, 8 * 1024 * 1024))
        raw.mark(2)
        val compressed = raw.read() == 31 && raw.read() == 139
        raw.reset()
        val stream = if (compressed) GZIPInputStream(raw, 16_384) else raw
        return Limit(stream, 16 * 1024 * 1024).use { parse(it) }
    }

    private fun parse(stream: InputStream): Guide {
        val xml = Xml.newPullParser()
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        xml.setInput(stream, "UTF-8")
        val rows = mutableMapOf<String, MutableList<Programme>>()
        val aliases = mutableMapOf<String, String>()
        var id = ""
        var start = 0L
        var stop = 0L
        var title = ""
        var count = 0
        var complete = false
        fun attribute(name: String) = xml.getAttributeValue(null, name)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            when (xml.nextToken()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.DOCDECL -> throw IOException("Unsupported document type")
                XmlPullParser.START_TAG -> when (xml.depth) {
                    1 -> require(!complete && xml.name == "tv")
                    2 -> {
                        id = ""
                        if (xml.name == "channel" || xml.name == "programme") {
                            val line = xml.name == "programme"
                            val key = attribute(if (line) "channel" else "id").orEmpty()
                            if (key.length !in 1..160) continue
                            if (line) {
                                start = timestamp(attribute("start")) ?: continue
                                stop = timestamp(attribute("stop")) ?: continue
                                if (stop <= start || stop - start > 86_400_000 ||
                                    stop <= now - 6 * HOUR || start > now + 42 * HOUR) continue
                                title = ""
                            }
                            id = Guide.key(key)
                        }
                    }
                    3 -> if (id.isNotBlank()) when (xml.name) {
                        "display-name" -> {
                            val name = Guide.key(xml.nextText())
                            if (name.length in 1..160 && aliases.size < 4096) aliases[name] = id
                        }
                        "title" -> if (title.isEmpty()) {
                            title = xml.nextText().trim().take(120).replace('\n', ' ').replace('\r', ' ')
                        }
                    }
                    else -> require(xml.depth <= 32)
                }
                XmlPullParser.END_TAG -> if (xml.depth == 1 && xml.name == "tv") {
                    complete = true
                } else if (xml.depth == 2 && xml.name == "programme" &&
                    id.isNotBlank() && title.isNotBlank()) {
                    require(++count <= 30_000)
                    rows.getOrPut(id) { mutableListOf() }.add(Programme(start, stop, title))
                }
            }
        }
        require(complete && rows.size <= 2048 && rows.values.any { row -> row.any { it.stop > now } })
        return Guide(rows.mapValues { (_, values) -> values.sortedBy { it.start }.distinctBy { it.start } }, aliases)
    }

    companion object {
        const val HOUR = 3_600_000L
    }
}

internal class Limit(
    stream: InputStream, private var remaining: Int, private val timeoutMs: Long = 30_000
) : FilterInputStream(stream) {
    private val started = System.nanoTime()

    private fun checkTime() {
        if (Thread.currentThread().isInterrupted || System.nanoTime() - started >= timeoutMs * 1_000_000L) {
            throw InterruptedIOException()
        }
    }

    private fun account(read: Int): Int {
        checkTime()
        if (read > 0) {
            remaining -= read
            if (remaining < 0) throw IOException("Response too large")
        }
        return read
    }

    override fun available() = minOf(remaining, super.available())

    override fun read(): Int {
        checkTime()
        return super.read().also { if (it >= 0) account(1) }
    }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        checkTime()
        return account(super.read(buffer, offset, minOf(remaining + 1, count)))
    }
}
