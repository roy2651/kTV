package dev.ktv.player

import android.content.Context
import androidx.core.content.edit
import dev.ktv.data.Catalog
import dev.ktv.data.Channel
import dev.ktv.data.Playlist

internal enum class RouteMode(val label: String) {
    AUTO("智能优选"), IPTV("家庭 IPTV 优先"), INTERNET("网络线路优先")
}

internal enum class Outcome(val label: String) {
    FRAME("已出画"), STABLE("稳定"), STALL("缓冲"), TIMEOUT("超时"), INPUT("源异常"), OUTPUT("播放异常")
}

internal data class Observation(
    val time: Long, val outcome: Outcome, val firstMs: Long = 0, val height: Int = 0, val stalls: Int = 0,
    val outputAt: Long? = if (outcome == Outcome.OUTPUT) time else null
) {
    val failed get() = outcome == Outcome.INPUT || outcome == Outcome.TIMEOUT || outcome == Outcome.OUTPUT
    fun encode() = listOf(time, outcome.name, firstMs, height, stalls, outputAt ?: "").joinToString(",")
    fun describe(): String = buildList {
        if (outcome != Outcome.STALL) add(outcome.label)
        if (!failed && height > 0) add("${height}p")
        if (!failed) add("首帧${firstMs}ms")
        if (stalls > 0) add(if (stalls >= 3) "缓冲3次以上" else "缓冲${stalls}次")
    }.joinToString(" ")

    companion object {
        fun decode(raw: String): Observation? = runCatching {
            val f = raw.split(',')
            val row = Observation(f[0].toLong(), Outcome.valueOf(f[1]), f[2].toLong(), f[3].toInt(), f[4].toInt())
            row.copy(outputAt = f.getOrNull(5)?.toLongOrNull() ?: row.outputAt)
        }.getOrNull()
    }
}

/** Last five actual attempts per address. No polling, token storage or per-frame writes. */
internal class RouteHistory(context: Context, private val now: () -> Long = System::currentTimeMillis) {
    private val settings = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val store = context.getSharedPreferences("routeHistory", Context.MODE_PRIVATE)
    private val recent = linkedMapOf<String, List<Observation>>()

    init {
        // Channel aliases may change after an upgrade. Keep the old safety latch effective.
        val blocked = settings.all.filter { (k, v) -> k.startsWith("blocked/stream/") && v == true }
        if (blocked.isNotEmpty()) settings.edit {
            for (key in blocked.keys) {
                val canonical = "blocked/" + Catalog.canonicalId(key.removePrefix("blocked/"))
                if (canonical != key) {
                    putBoolean(canonical, true)
                    remove(key)
                }
            }
        }
        val time = now()
        val rows = store.all
        for ((key, raw) in rows) {
            // Older versions stored a single observation without a separator.
            val rowsForRoute = (raw as? String)?.split('|')?.mapNotNull(Observation::decode)
                ?.filter { time - it.time in 0..WEEK }?.take(DEPTH).orEmpty()
            if (rowsForRoute.isNotEmpty()) recent[key] = rowsForRoute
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

    var compatible: Boolean
        get() = settings.getBoolean("compatible", false)
        set(value) = settings.edit { putBoolean("compatible", value) }
    val preferQuality get() = highBitrate && !compatible

    // Independent of menu order. A refresh can replace or reorder a channel's URLs.
    private fun key(url: String): String {
        val hash = url.fold(-3750763034362895579L) { h, c -> (h xor c.code.toLong()) * 1099511628211L }
        return "${url.length}.$hash"
    }

    private fun attempts(url: String, time: Long = now()) =
        recent[key(url)]?.filter { time - it.time in 0..WEEK }.orEmpty()

    var revision = 0L
        private set

    fun lookup(url: String) = recent[key(url)]?.firstOrNull()?.takeIf { now() - it.time in 0..WEEK }

    private fun isolated(row: Observation?, time: Long) = row?.outputAt?.let { time - it in 0..WEEK } == true
    fun isolated(url: String) = isolated(lookup(url), now())

    fun playable(channel: Channel) = channel.routes.any { lookup(it)?.failed == false } &&
        !settings.getBoolean("blocked/${channel.id}", false)

    // An untried fallback is never evidence of a dead channel.
    fun suspect(channel: Channel): Boolean {
        val time = now()
        return channel.routes.all { url ->
            val rows = attempts(url, time)
            isolated(rows.firstOrNull(), time) || (rows.size >= 2 && rows[0].failed && rows[1].failed)
        }
    }

    fun clearNetworkFailures(channel: Channel) {
        store.edit {
            for (url in channel.routes) {
                val id = key(url)
                val rows = recent[id] ?: continue
                if (isolated(rows.firstOrNull(), now())) continue
                // Do not resurrect an older success as the most recent result.
                if (rows.first().failed) {
                    recent.remove(id)
                    remove(id)
                    revision++
                }
            }
        }
    }

    fun failures(channels: List<Channel>): List<String> {
        val clock = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.CHINA)
        return channels.flatMap { entry ->
            entry.routes.mapIndexedNotNull { index, url ->
                val row = attempts(url).firstOrNull { it.failed } ?: return@mapIndexedNotNull null
                row to "${entry.name}  ·  线路 ${index + 1}"
            }
        }.sortedByDescending { it.first.time }.take(12).map { (row, name) ->
            "${clock.format(java.util.Date(row.time))}   ${row.outcome.label}   $name"
        }
    }

    private fun coolDown(rows: List<Observation>): Long {
        if (isolated(rows.firstOrNull(), now())) return WEEK + 1
        return when (rows.takeWhile { it.failed }.size) {
            0 -> 0L
            1 -> 120_000L
            2 -> 600_000L
            else -> 1_800_000L
        }
    }

    fun describe(url: String): String {
        val rows = attempts(url)
        val last = rows.firstOrNull() ?: return "未测试"
        if (isolated(last, now())) return "播放异常 · 仅手动重试"
        val trend = if (rows.size > 1) "${rows.count { !it.failed }}/${rows.size} 成功  " else ""
        val deferred = if (now() - last.time < coolDown(rows)) "暂缓  " else ""
        return deferred + trend + last.describe()
    }

    fun record(url: String, outcome: Outcome, firstMs: Long = 0, height: Int = 0, stalls: Int = 0,
               newAttempt: Boolean = true) {
        val id = key(url)
        val current = Observation(now(), outcome, firstMs, height, stalls)
        val prior = recent[id]?.firstOrNull()
        // A manual retry that cannot connect says nothing about decoder recovery.
        val row = if (current.failed && outcome != Outcome.OUTPUT && isolated(prior, current.time))
            current.copy(outputAt = prior?.outputAt) else current
        revision++
        // Frame, buffering, recovery and failure for a single tune occupy just one slot.
        val previous = recent[id].orEmpty().drop(if (newAttempt) 0 else 1)
        val rows = listOf(row) + previous.filter { row.time - it.time in 0..WEEK }.take(DEPTH - 1)
        store.edit {
            if (id !in recent && recent.size >= 256) {
                val oldest = recent.minBy { it.value.first().time }.key
                recent.remove(oldest)
                remove(oldest)
            }
            recent[id] = rows
            putString(id, rows.joinToString("|") { it.encode() })
        }
    }

    fun order(entry: Channel, manual: Int? = null): RouteOrder {
        val policy = mode
        val quality = preferQuality
        val remembered = settings.getString("route/${entry.id}", null)
        val time = now()
        val chosen = manual?.mod(entry.routes.size)
        val cooling = mutableSetOf<Int>()
        val scores = entry.routes.mapIndexed { i, url ->
            if (i == chosen) return@mapIndexed Int.MAX_VALUE
            val rows = attempts(url, time)
            val row = rows.firstOrNull()
            if (row != null && time - row.time < coolDown(rows)) cooling.add(i)
            if (isolated(row, time)) return@mapIndexed Int.MIN_VALUE
            val lan = Playlist.isMulticast(url)
            val preferred = (lan && policy == RouteMode.IPTV) || (!lan && policy == RouteMode.INTERNET)
            var score = if (preferred) 250 else 0
            if (url.hashCode().toString() == remembered) score += 4
            if (row != null && !row.failed) {
                score += if (row.outcome == Outcome.STABLE) 60 else 25
                score -= row.stalls.coerceIn(0, 3) * 20
                score -= (row.firstMs / 300).coerceIn(0, 20).toInt()
                if (quality) score += (row.height / 30).coerceIn(0, 150)
            } else if (row != null) score -= 10
            for (past in rows.drop(1)) {
                score += when {
                    past.failed -> -18
                    past.stalls > 0 -> -6
                    past.outcome == Outcome.STABLE -> 7
                    else -> 2
                }
            }
            score
        }
        return RouteOrder(scores.size, chosen ?: 0, cooling) { scores[it] }
    }

    private companion object {
        const val DEPTH = 5
        const val WEEK = 7 * 24 * 60 * 60 * 1000L
    }
}
