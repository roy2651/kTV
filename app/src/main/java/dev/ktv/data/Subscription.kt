package dev.ktv.data

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

data class Subscription(
    val channels: List<Channel> = emptyList(),
    val url: String = "",
    val updatedAt: Long = 0L,
) {
    fun needsRefresh(now: Long, interval: Long = 6 * 3_600_000L) =
        url.isNotBlank() && (now < updatedAt || now - updatedAt >= interval)
}

internal class ShrunkPlaylist : IOException()

/** Network I/O stays outside the process-wide lock used by readers and writers of each AtomicFile. */
class SubscriptionStore(private val context: Context, private val online: Boolean = false, private val slot: Int = 0) {
    // Slot zero keeps the 2.3 file (including its AtomicFile backup) in place.
    private val filename = when {
        online && slot == 1 -> "directory.cache"
        online -> "community.cache"
        slot == 0 -> "playlist.cache"
        else -> "playlist-$slot.cache"
    }
    private val cache = AtomicFile(File(context.filesDir, filename))
    private val lock = if (online) communityLock else personalLock

    private companion object {
        val communityLock = Any()
        val personalLock = Any()
    }

    private fun parse(text: String, url: String) =
        if (online) Catalog.online(text, secondary = slot == 1) else Playlist.parse(text, url, multicast = url.isEmpty())

    fun refreshCommunity(previous: Subscription, valid: () -> Boolean = { true }): Subscription {
        check(online)
        for (address in if (slot == 1) Catalog.directory else Catalog.mirrors) {
            if (!valid()) throw IOException("Cancelled")
            try {
                return fetch(address, previous, valid)
            } catch (_: IOException) {
                // Try the other HTTPS endpoint.
            } catch (_: IllegalArgumentException) {
                // A missing or incomplete feed must not erase the previous snapshot.
            }
        }
        throw IOException("No valid channel list")
    }

    fun read(): Subscription {
        val (updated, url, text) = synchronized(lock) {
            // openRead restores a legacy .bak even if the base file is missing.
            try {
                cache.openRead().bufferedReader().use { reader ->
                    val updated = reader.readLine()?.toLongOrNull() ?: throw IOException()
                    val url = reader.readLine() ?: throw IOException()
                    Triple(updated, url, reader.readText())
                }
            } catch (_: FileNotFoundException) {
                return Subscription()
            }
        }
        return Subscription(parse(text, url), url, updated)
    }

    fun importText(text: String): Subscription {
        require(!online && text.toByteArray().size <= 2 * 1024 * 1024)
        return replace(text, "")
    }

    fun importFile(uri: Uri): Subscription {
        require(uri.scheme == "content")
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException()
        return replace(stream.use { boundedText(it) }, "")
    }

    fun fetch(url: String, previous: Subscription? = null, valid: () -> Boolean = { true }): Subscription {
        require(Playlist.isHttpUrl(url))
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = if (online) 4_000 else 8_000
            connection.readTimeout = if (online) 6_000 else 12_000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/x-mpegURL, text/plain, */*")
            if (connection.responseCode != 200) throw IOException()
            val body = connection.inputStream.use { boundedText(it) }
            return replace(body, url, previous, valid)
        } finally {
            connection.disconnect()
        }
    }

    private fun boundedText(stream: InputStream): String {
        val max = 2 * 1024 * 1024
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        val start = System.nanoTime()
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (Thread.currentThread().isInterrupted || out.size() + count > max ||
                System.nanoTime() - start > 30_000_000_000L) {
                throw IOException()
            }
            out.write(buffer, 0, count)
        }
        return out.toString("UTF-8")
    }

    private fun replace(text: String, url: String, previous: Subscription? = null,
                        valid: () -> Boolean = { true }): Subscription {
        val channels = parse(text, url)
        require(channels.isNotEmpty())
        if (previous != null && (online || url == previous.url) && previous.channels.size >= 10) {
            val before = previous.channels.distinctBy { it.id }.size
            if (before >= 10 && channels.distinctBy { it.id }.size * 2 <= before) throw ShrunkPlaylist()
        }
        val result = Subscription(channels, url, System.currentTimeMillis())
        val bytes = "${result.updatedAt}\n$url\n$text".toByteArray()
        synchronized(lock) {
            // A cancelled refresh must not resurrect a removed/replaced subscription.
            if (!valid()) throw IOException("Cancelled")
            val output = cache.startWrite()
            try {
                output.write(bytes)
                cache.finishWrite(output)
            } catch (e: Exception) {
                cache.failWrite(output)
                throw e
            }
        }
        return result
    }

    fun clear(): Subscription {
        synchronized(lock) { cache.delete() }
        return Subscription()
    }
}
