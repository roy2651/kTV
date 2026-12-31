package dev.ktv.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.LruCache
import android.widget.ImageView
import androidx.core.view.isVisible
import dev.ktv.data.Channel
import dev.ktv.data.Limit
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Request visible, bundled station names only. Never follow image URLs from untrusted playlists. */
internal class ChannelLogos(context: Context) {
    private val directory = File(context.cacheDir, "logos")
    private val memory = LruCache<String, Bitmap>(48)
    private val handler = Handler(Looper.getMainLooper())
    private val failed = mutableSetOf<String>()
    private val waiting = mutableMapOf<String, MutableSet<ImageView>>()
    private val jobs = mutableMapOf<String, Future<*>>()
    private var allowed = emptySet<String>()
    private var generation = 0

    fun allow(names: Set<String>) {
        if (names == allowed) return
        generation++
        handler.removeCallbacksAndMessages(null)
        jobs.values.forEach { it.cancel(true) }
        jobs.clear()
        waiting.clear()
        failed.clear()
        allowed = names
    }

    fun bind(view: ImageView, channel: Channel) {
        val name = channel.id.removePrefix("stream/")
        val key = if (name in allowed) name.replace("CCTV-", "CCTV") else ""
        if (key == view.tag && (view.isVisible || key.isEmpty())) return
        view.tag = key
        // These station marks use white lettering on a transparent background.
        view.backgroundTintList = if (key.startsWith("CCTV") || key.startsWith("CGTN"))
            ColorStateList.valueOf(0xff34445b.toInt()) else null
        val bitmap = memory.get(key)
        view.setImageBitmap(bitmap)
        view.isVisible = bitmap != null
        if (bitmap != null || key.isEmpty() || key in failed) return
        val pending = waiting.getOrPut(key) { mutableSetOf() }
        if (!pending.add(view) || pending.size > 1) return
        handler.postDelayed({
            if (pending.none { it.tag == key && it.isAttachedToWindow && (it.parent as? android.view.View)?.isShown == true }) {
                waiting.remove(key)
                pending.forEach { if (it.tag == key) it.tag = null }
                return@postDelayed
            }
            val token = generation
            jobs[key] = worker.submit {
                val loaded = runCatching { load(key) }.getOrNull()
                handler.post {
                    if (token != generation) return@post
                    jobs.remove(key)
                    waiting.remove(key)
                    if (loaded == null) failed.add(key) else memory.put(key, loaded)
                    pending.filter { it.tag == key }.forEach {
                        it.setImageBitmap(loaded)
                        it.isVisible = loaded != null
                    }
                }
            }
        }, 350)
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outMimeType != "image/png" || options.outWidth !in 1..2048 || options.outHeight !in 1..2048) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 160) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun load(key: String): Bitmap? {
        val file = File(directory, Uri.encode(key) + ".png")
        val cache = AtomicFile(file)
        val saved = runCatching { decode(cache.openRead().use { Limit(it, MAX_BYTES).readBytes() }) }.getOrNull()
        if (Thread.currentThread().isInterrupted) return null
        if (saved != null && System.currentTimeMillis() - file.lastModified() in 0..604_800_000L) return saved
        val connection = URL("https://tb.zbds.top/logo/${Uri.encode(key)}.png").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3000
            connection.readTimeout = 4000
            if (connection.responseCode != 200) return saved
            val bytes = connection.inputStream.use { Limit(it, MAX_BYTES, timeoutMs = 8000).readBytes() }
            val logo = decode(bytes) ?: return saved
            runCatching {
                directory.mkdirs()
                val out = cache.startWrite()
                try {
                    out.write(bytes)
                    cache.finishWrite(out)
                } catch (e: Exception) {
                    cache.failWrite(out)
                }
            }
            return logo
        } catch (_: Exception) {
            return saved
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val MAX_BYTES = 384 * 1024
        val worker = Executors.newSingleThreadExecutor()
    }
}
