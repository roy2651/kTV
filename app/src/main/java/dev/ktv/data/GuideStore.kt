package dev.ktv.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import androidx.core.content.edit
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** One writer across Activity recreation. No cache is shared between unrelated feed URLs. */
internal class GuideCache(directory: File) {
    private val cache = AtomicFile(File(directory, "programmes.bin"))
    private fun fingerprint(address: String) =
        MessageDigest.getInstance("SHA-256").digest(address.toByteArray())

    fun load(address: String): Pair<Long, Guide>? = runCatching {
        DataInputStream(cache.openRead().buffered()).use { input ->
            val digest = ByteArray(32)
            input.readFully(digest)
            if (!digest.contentEquals(fingerprint(address))) return null
            val time = input.readLong()
            fun count(max: Int) = input.readInt().also { require(it in 0..max) }
            val aliases = mutableMapOf<String, String>()
            repeat(count(4096)) {
                val key = input.readUTF()
                aliases[key] = input.readUTF()
            }
            val rows = mutableMapOf<String, List<Programme>>()
            var remaining = 30_000
            repeat(count(2048)) {
                val id = input.readUTF()
                val size = count(remaining)
                remaining -= size
                rows[id] = List(size) {
                    Programme(input.readLong(), input.readLong(), input.readUTF()).also { require(it.stop > it.start) }
                }
            }
            time to Guide(rows, aliases)
        }
    }.getOrNull()

    fun save(address: String, time: Long, guide: Guide) {
        val stream = cache.startWrite()
        try {
            val output = DataOutputStream(stream.buffered())
            output.write(fingerprint(address))
            output.writeLong(time)
            output.writeInt(guide.aliases.size)
            guide.aliases.forEach { (alias, id) -> output.writeUTF(alias); output.writeUTF(id) }
            output.writeInt(guide.rows.size)
            guide.rows.forEach { (id, shows) ->
                output.writeUTF(id)
                output.writeInt(shows.size)
                for (show in shows) {
                    output.writeLong(show.start)
                    output.writeLong(show.stop)
                    output.writeUTF(show.title)
                }
            }
            output.flush()
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            cache.finishWrite(stream)
        } catch (e: Exception) {
            cache.failWrite(stream)
            throw e
        }
    }
}

internal class GuideStore(context: Context, private val changed: () -> Unit) {
    private val prefs = context.getSharedPreferences("viewing", Context.MODE_PRIVATE)
    private val cache = GuideCache(context.cacheDir)
    private val handler = Handler(Looper.getMainLooper())
    private val retry = Runnable { sync(mode, force = true) }
    private var mode = Sources.Mode.FIXED
    private var generation = 0
    private var job: Future<*>? = null
    private var lastUrl: String? = null
    private var displayedUrl = ""
    var guide = Guide()
        private set
    var status = "暂无节目单"
        private set
    val custom get() = prefs.getString("xmltv", "").orEmpty()
    val enabled get() = prefs.getBoolean("guideEnabled", true)
    val url get() = when {
        !enabled -> ""
        custom.isNotBlank() -> custom
        mode == Sources.Mode.ALL -> DEFAULT
        else -> ""
    }

    fun configure(address: String, active: Boolean) {
        require(address.isBlank() || Playlist.isHttpUrl(address))
        prefs.edit { putBoolean("guideEnabled", active); putString("xmltv", address) }
        sync(mode, force = true)
    }

    fun sync(sourceMode: Sources.Mode, force: Boolean = false) {
        mode = sourceMode
        val address = url
        if (!force && lastUrl == address) return
        stop()
        lastUrl = address
        val token = generation
        if (address != displayedUrl) {
            guide = Guide()
            displayedUrl = address
        }
        val existing = guide.takeIf { it.rows.isNotEmpty() }
        if (address.isEmpty()) {
            status = if (enabled) "可在播放源中添加节目单" else "节目单已关闭"
            changed()
            return
        }
        status = "正在读取节目单…"
        changed()
        job = worker.submit {
            val now = System.currentTimeMillis()
            val previous = cache.load(address)
            val age = previous?.let { now - it.first }
            val usable = (previous?.second ?: existing)?.takeIf {
                it.rows.values.any { row -> (row.lastOrNull()?.stop ?: 0L) > now }
            }
            fun publish(value: Guide?, message: String, delay: Long = 0L) {
                handler.post {
                    if (token != generation) return@post
                    if (value != null) guide = value
                    status = message
                    if (delay > 0) handler.postDelayed(retry, delay)
                    changed()
                }
            }
            if (!force && usable != null && age != null && age in 0 until REFRESH) {
                publish(usable, "已读取节目单", REFRESH - age)
                return@submit
            }
            if (usable != null) publish(usable, "正在更新节目单…")
            if (Thread.currentThread().isInterrupted) return@submit
            try {
                val next = fetch(address, now)
                try {
                    cache.save(address, now, next)
                } catch (cancelled: InterruptedIOException) {
                    throw cancelled
                } catch (_: IOException) {
                    // Low disk space must not suppress the successfully parsed schedule.
                }
                publish(next, "节目单已更新", REFRESH)
            } catch (_: Exception) {
                publish(usable ?: Guide(), if (usable == null) "节目单暂不可用" else "使用上次的节目单", 30 * 60_000L)
            }
        }
    }

    private fun fetch(address: String, now: Long): Guide {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4500
            connection.readTimeout = 7000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            require(connection.responseCode == 200)
            return connection.inputStream.use { XmlGuide(now).read(it) }
        } finally {
            connection.disconnect()
        }
    }

    fun stop() {
        generation++
        lastUrl = null
        job?.cancel(true)
        job = null
        handler.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val DEFAULT = "https://epg.zsdc.eu.org/t.xml.gz"
        const val REFRESH = 6 * XmlGuide.HOUR
        val worker = Executors.newSingleThreadExecutor()
    }
}
