package dev.ktv.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** One short-lived, interface-bound HTTP/1.1 server. No cookies, external files or URL credentials. */
internal class PhoneServer(
    val address: InetAddress,
    private val page: ByteArray,
    private val command: (JSONObject) -> JSONObject
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val token = Base64.encodeToString(ByteArray(24).also(random::nextBytes),
        Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    val pin = (100000 + random.nextInt(900000)).toString()
    private var tries = 5
    private val pool = Executors.newFixedThreadPool(3)
    private val clients = ConcurrentHashMap<Socket, Boolean>()
    private val listener = ServerSocket()
    private val expiresAt = SystemClock.elapsedRealtime() + LIFETIME
    @Volatile private var closed = false
    private val live get() = !closed && SystemClock.elapsedRealtime() < expiresAt
    val host get() = "${address.hostAddress}:${listener.localPort}"
    val origin get() = "http://$host"
    val link get() = "$origin/#$token"

    @Synchronized private fun exchange(value: String): Boolean {
        if (!live || value.length != 6 || tries <= 0) return false
        tries--
        if (value != pin) return false
        tries = 0
        return true
    }

    fun start() {
        require(address is Inet4Address && (address.isSiteLocalAddress || address.isLoopbackAddress))
        listener.bind(java.net.InetSocketAddress(address, 0), 4)
        pool.execute {
            while (live) {
                val client = try { listener.accept() } catch (_: Exception) { break }
                val remote = client.inetAddress
                clients[client] = true
                if (!live || clients.size > 4 || !(remote.isSiteLocalAddress || remote.isLoopbackAddress)) {
                    discard(client)
                    continue
                }
                try {
                    pool.execute {
                        try { serve(client) } catch (_: Exception) {
                            // A disconnected phone or malformed request must never stop playback.
                        } finally { discard(client) }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) { discard(client) }
            }
        }
    }

    private fun discard(client: Socket) {
        clients.remove(client)
        runCatching { client.close() }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 5000
        val input = BufferedInputStream(client.getInputStream())
        val until = SystemClock.elapsedRealtime() + 10_000L
        var remaining = 16_384
        fun line(): String {
            val row = StringBuilder()
            while (true) {
                require(--remaining >= 0 && SystemClock.elapsedRealtime() < until)
                val c = input.read()
                require(c >= 0)
                if (c == 10) return row.toString().removeSuffix("\r")
                row.append(c.toChar())
            }
        }
        val request = line()
        val fields = mutableMapOf<String, String>()
        while (true) {
            val row = line()
            if (row.isEmpty()) break
            val key = row.substringBefore(':').lowercase(Locale.ROOT)
            require(':' in row && key !in fields)
            fields[key] = row.substringAfter(':').trim()
        }
        fun reply(status: String, content: ByteArray = byteArrayOf(), html: Boolean = false) {
            val type = if (html) "text/html" else "application/json"
            val headers = listOf("HTTP/1.1 $status", "Content-Type: $type; charset=utf-8",
                "Content-Length: ${content.size}", "Connection: close", "Cache-Control: no-store",
                "X-Content-Type-Options: nosniff", "Referrer-Policy: no-referrer",
                "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
            client.getOutputStream().buffered().use {
                it.write((headers.joinToString("\r\n") + "\r\n\r\n").toByteArray())
                it.write(content)
            }
        }
        if (!live || fields["host"] != host || "transfer-encoding" in fields) return reply("403 Forbidden")
        if (request == "GET / HTTP/1.1") return reply("200 OK", page, true)
        if (request != "POST /api HTTP/1.1") return reply("404 Not Found")
        if (fields["origin"] != origin || fields["content-type"]?.substringBefore(';') != "application/json")
            return reply("403 Forbidden")
        val credential = fields["x-ktv"] ?: return reply("403 Forbidden")
        if (credential != token && credential.length != 6) return reply("403 Forbidden")
        val size = fields["content-length"]?.toIntOrNull() ?: 0
        if (size !in 1..MAX_BODY || credential != token && size > 128) return reply("413 Too Large")
        val bytes = ByteArray(size)
        var n = 0
        while (n < size) {
            require(live && SystemClock.elapsedRealtime() < until)
            val read = input.read(bytes, n, size - n)
            require(read > 0)
            n += read
        }
        if (credential != token) {
            if (exchange(credential)) {
                return reply("200 OK", JSONObject().put("token", token).toString().toByteArray())
            }
            return reply("403 Forbidden")
        }
        val response = runCatching {
            val payload = parseRequest(bytes.toString(Charsets.UTF_8))
            val task = FutureTask {
                check(live)
                command(payload)
            }
            main.post(task)
            try { task.get(8, TimeUnit.SECONDS) } finally { main.removeCallbacks(task) }
        }.getOrElse { JSONObject().put("error", "设置未保存，请检查文件、频道和分类名称") }
        reply("200 OK", response.toString().toByteArray())
    }

    override fun close() {
        closed = true
        runCatching { listener.close() }
        for (client in clients.keys) discard(client)
        pool.shutdownNow()
    }

    companion object {
        const val LIFETIME = 10 * 60_000L
        private const val MAX_BODY = 3 * 1024 * 1024
        // Check depth and total nodes before handing input to the recursive JSONObject parser.
        fun parseRequest(text: String): JSONObject {
            android.util.JsonReader(text.reader()).use { reader ->
                var count = 0
                var depth = 0
                while (true) {
                    require(++count <= 60_000 && depth in 0..12)
                    when (reader.peek()) {
                        android.util.JsonToken.END_DOCUMENT -> break
                        android.util.JsonToken.BEGIN_OBJECT -> { reader.beginObject(); depth++ }
                        android.util.JsonToken.END_OBJECT -> { reader.endObject(); depth-- }
                        android.util.JsonToken.BEGIN_ARRAY -> { reader.beginArray(); depth++ }
                        android.util.JsonToken.END_ARRAY -> { reader.endArray(); depth-- }
                        android.util.JsonToken.NAME -> reader.nextName()
                        else -> reader.skipValue()
                    }
                }
            }
            return JSONObject(text)
        }

        fun localAddress(context: Context): InetAddress? {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = manager.activeNetwork ?: return null
            val caps = manager.getNetworkCapabilities(network) ?: return null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return null
            return manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        }
    }
}
