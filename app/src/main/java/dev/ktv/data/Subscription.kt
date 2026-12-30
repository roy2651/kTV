package dev.ktv.data

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

data class Subscription(
    val channels: List<Channel> = emptyList(),
    val url: String = "",
    val updatedAt: Long = 0L,
) {
    fun needsRefresh(now: Long) = url.isNotBlank() && now - updatedAt >= 6 * 60 * 60 * 1000L
}

/** Single writer. A failed download or invalid list must not replace the last good snapshot. */
class SubscriptionStore(private val context: Context, private val online: Boolean = false) {
    private val filename = if (online) "community.cache" else "playlist.cache"
    private val cache = AtomicFile(File(context.filesDir, filename))

    private fun parse(text: String, url: String) =
        if (online) Catalog.online(text) else Playlist.parse(text, url)

    fun refreshCommunity(): Subscription {
        check(online)
        for (address in Catalog.mirrors) {
            try {
                return fetch(address)
            } catch (_: IOException) {
                // Try the other HTTPS endpoint.
            } catch (_: IllegalArgumentException) {
                // A missing or incomplete feed must not erase the previous snapshot.
            }
        }
        throw IOException("No valid channel list")
    }

    fun read(): Subscription {
        if (!cache.baseFile.exists()) return Subscription()
        return cache.openRead().bufferedReader().use { reader ->
            val updated = reader.readLine()?.toLongOrNull() ?: throw IOException()
            val url = reader.readLine() ?: throw IOException()
            Subscription(parse(reader.readText(), url), url, updated)
        }
    }

    fun importFile(uri: Uri): Subscription {
        require(uri.scheme == "content")
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException()
        return replace(stream.use { boundedText(it) }, "")
    }

    fun fetch(url: String): Subscription {
        require(Playlist.isHttpUrl(url))
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = if (online) 4_000 else 8_000
            connection.readTimeout = if (online) 6_000 else 12_000
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/x-mpegURL, text/plain, */*")
            if (connection.responseCode != 200) throw IOException()
            val body = connection.inputStream.use { boundedText(it) }
            return replace(body, url)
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
            if (out.size() + count > max || System.nanoTime() - start > 30_000_000_000L) {
                throw IOException()
            }
            out.write(buffer, 0, count)
        }
        return out.toString("UTF-8")
    }

    private fun replace(text: String, url: String): Subscription {
        val channels = parse(text, url)
        require(channels.isNotEmpty())
        val result = Subscription(channels, url, System.currentTimeMillis())
        val output = cache.startWrite()
        try {
            output.write("${result.updatedAt}\n$url\n$text".toByteArray())
            cache.finishWrite(output)
        } catch (e: Exception) {
            cache.failWrite(output)
            throw e
        }
        return result
    }

    fun clear(): Subscription {
        cache.delete()
        return Subscription()
    }
}
