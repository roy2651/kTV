package dev.ktv.player

import android.content.Context
import androidx.core.content.edit
import dev.ktv.data.Channel
import dev.ktv.data.Playlist

internal enum class RouteMode(val label: String) {
    AUTO("智能优选"), IPTV("家庭 IPTV 优先"), INTERNET("网络线路优先")
}

internal enum class Outcome(val label: String) {
    FRAME("已出画"), STABLE("稳定"), STALL("缓冲"), TIMEOUT("超时"), INPUT("源异常"), OUTPUT("播放异常")
}

internal data class Observation(
    val time: Long, val outcome: Outcome, val firstMs: Long = 0, val height: Int = 0, val stalls: Int = 0
) {
    val failed get() = outcome == Outcome.INPUT || outcome == Outcome.TIMEOUT || outcome == Outcome.OUTPUT
    fun encode() = listOf(time, outcome.name, firstMs, height, stalls).joinToString(",")
    fun describe(): String = buildList {
        if (outcome != Outcome.STALL) add(outcome.label)
        if (!failed && height > 0) add("${height}p")
        if (!failed) add("首帧${firstMs}ms")
        if (stalls > 0) add(if (stalls >= 3) "缓冲3次以上" else "缓冲${stalls}次")
    }.joinToString(" ")

    companion object {
        fun decode(raw: String): Observation? = runCatching {
            val f = raw.split(',')
            Observation(f[0].toLong(), Outcome.valueOf(f[1]), f[2].toLong(), f[3].toInt(), f[4].toInt())
        }.getOrNull()
    }
}

/** Latest real viewing attempt per address. No polling, token storage or per-frame writes. */
internal class RouteHistory(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val settings = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val store = context.getSharedPreferences("routeHistory", Context.MODE_PRIVATE)
    private val recent = linkedMapOf<String, Observation>()

    init {
        val time = now()
        val rows = store.all
        for ((key, raw) in rows) {
            val row = (raw as? String)?.let(Observation::decode) ?: continue
            if (time - row.time in 0..WEEK) recent[key] = row
        }
        val expired = rows.keys - recent.keys
        if (expired.isNotEmpty()) store.edit { expired.forEach { remove(it) } }
    }

    var mode: RouteMode
        get() = RouteMode.entries.find { it.name == settings.getString("routeMode", null) } ?: RouteMode.AUTO
        set(value) = settings.edit { putString("routeMode", value.name) }
    var highBitrate: Boolean
        get() = settings.getBoolean("highBitrate", false)
        set(value) = settings.edit { putBoolean("highBitrate", value) }

    // Independent of menu order. A refresh can replace or reorder a channel's URLs.
    private fun key(url: String): String {
        val hash = url.fold(-3750763034362895579L) { h, c -> (h xor c.code.toLong()) * 1099511628211L }
        return "${url.length}.$hash"
    }

    fun lookup(url: String) = recent[key(url)]?.takeIf { now() - it.time in 0..WEEK }

    fun record(url: String, outcome: Outcome, firstMs: Long = 0, height: Int = 0, stalls: Int = 0) {
        val id = key(url)
        val row = Observation(now(), outcome, firstMs, height, stalls)
        store.edit {
            if (id !in recent && recent.size >= 256) {
                val oldest = recent.minBy { it.value.time }.key
                recent.remove(oldest)
                remove(oldest)
            }
            recent[id] = row
            putString(id, row.encode())
        }
    }

    fun order(entry: Channel, manual: Int? = null): RouteOrder {
        val policy = mode
        val quality = highBitrate
        val remembered = settings.getString("route/${entry.id}", null)
        val time = now()
        val chosen = manual?.mod(entry.routes.size)
        val cooling = mutableSetOf<Int>()
        val scores = entry.routes.mapIndexed { i, url ->
            val row = lookup(url)
            val lan = Playlist.isMulticast(url)
            val preferred = (lan && policy == RouteMode.IPTV) || (!lan && policy == RouteMode.INTERNET)
            if (i != chosen && row?.failed == true && time - row.time < 120_000) cooling.add(i)
            if (i == chosen) return@mapIndexed Int.MAX_VALUE
            var score = if (preferred) 250 else 0
            if (url.hashCode().toString() == remembered) score += 4
            if (row != null && !row.failed) {
                score += if (row.outcome == Outcome.STABLE) 60 else 25
                score -= row.stalls.coerceIn(0, 3) * 20
                score -= (row.firstMs / 300).coerceIn(0, 20).toInt()
                if (quality) score += (row.height / 30).coerceIn(0, 150)
            } else if (row != null) score -= 10
            score
        }
        return RouteOrder(scores.size, chosen ?: 0, cooling) { scores[it] }
    }

    private companion object {
        const val WEEK = 7 * 24 * 60 * 60 * 1000L
    }
}
