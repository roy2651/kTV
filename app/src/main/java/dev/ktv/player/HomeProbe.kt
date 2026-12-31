package dev.ktv.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.ktv.data.Channel
import dev.ktv.data.Playlist
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Explicit, receive-only test. It never starts a player or changes the default network. */
@OptIn(UnstableApi::class)
internal class HomeProbe(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var task: Future<*>? = null
    private var generation = 0

    fun cancel() {
        generation++
        task?.cancel(true)
        task = null
        main.removeCallbacksAndMessages(null)
    }

    fun start(channels: List<Channel>, update: (String, Boolean?) -> Unit) {
        cancel()
        val token = generation
        task = worker.submit {
            val network = try { connection() } catch (_: SecurityException) { "网络未知" }
            val groups = targets(channels)
            val results = mutableListOf<String>()
            fun send(status: String, done: Boolean? = null) {
                val text = (listOf("家庭 IPTV  ·  $network", "") + results + status).joinToString("\n")
                main.post { if (token == generation) update(text, done) }
            }
            var received = false
            for (station in groups) {
                if (Thread.currentThread().isInterrupted) return@submit
                send("${station.name}    正在检测…")
                val result = try {
                    checkPackets(station.routes.first())
                    received = true
                    "收到 TS 数据"
                } catch (_: SocketTimeoutException) {
                    "未收到信号"
                } catch (_: IOException) {
                    "无法加入组播"
                } catch (_: SecurityException) {
                    "网络权限受限"
                }
                results.add("${station.name}    $result")
            }
            if (!Thread.currentThread().isInterrupted) {
                send(if (received) "\n收到数据，仍需实际选台验证画面。"
                    else "\n请检查 IPTV 接入和路由器组播转发。", received)
            }
        }
    }

    private fun connection(): String {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val caps = manager?.activeNetwork?.let { manager.getNetworkCapabilities(it) }
        return when {
            caps == null -> "网络未知"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "网线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            else -> "其他网络"
        }
    }

    private fun checkPackets(url: String) {
        val source = MulticastSource(app, SystemClock.elapsedRealtime() + 3000)
        try {
            source.open(DataSpec(url.toUri()))
            // MulticastSource accepts only aligned 188-byte MPEG-TS packets.
            val bytes = ByteArray(3 * 188)
            var read = 0
            while (read < bytes.size) read += source.read(bytes, read, bytes.size - read)
        } finally {
            source.close()
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        fun targets(channels: List<Channel>) = listOf("CCTV-1", "江苏卫视", "浙江卫视").mapNotNull { name ->
            channels.firstOrNull { it.name == name && Playlist.isMulticast(it.routes.first()) }
        }
    }
}
