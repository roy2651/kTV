package dev.ktv.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import dev.ktv.data.Playlist
import java.io.IOException
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** Extract only whole MPEG-TS packets, accepting raw UDP or RTP v2 with optional headers. */
internal class TransportPayload {
    var start = 0
        private set
    var end = 0
        private set

    fun parse(bytes: ByteArray, length: Int): Boolean {
        if (length !in 188..bytes.size) return false
        var offset = 0
        var limit = length
        val flags = bytes[0].toInt() and 255
        if (flags ushr 6 == 2) {
            offset = 12 + 4 * (flags and 15)
            if (flags and 16 != 0) {
                if (offset + 4 > limit) return false
                val words = ((bytes[offset + 2].toInt() and 255) shl 8) or (bytes[offset + 3].toInt() and 255)
                offset += 4 + 4 * words
            }
            if (flags and 32 != 0) {
                val padding = bytes[length - 1].toInt() and 255
                if (padding == 0) return false
                limit -= padding
            }
        }
        if (limit <= offset || (limit - offset) % 188 != 0) return false
        for (i in offset until limit step 188) if (bytes[i] != 0x47.toByte()) return false
        start = offset
        end = limit
        return true
    }
}

/** One group per open stream. Never forward packets or alter the device's default network. */
@OptIn(UnstableApi::class)
internal class MulticastSource(context: Context, private val deadlineMs: Long = Long.MAX_VALUE) : BaseDataSource(true) {
    private val app = context.applicationContext
    private val buffer = ByteArray(65_535)
    private val packet = DatagramPacket(buffer, buffer.size)
    private val payload = TransportPayload()
    private var socket: MulticastSocket? = null
    private var wifiLock: WifiManager.MulticastLock? = null
    private var address: Uri? = null
    private var cursor = 0
    private var limit = 0

    override fun getUri(): Uri? = address

    override fun open(dataSpec: DataSpec): Long {
        if (socket != null) throw IOException("Multicast already open")
        val uri = dataSpec.uri
        if (dataSpec.position != 0L || !Playlist.isMulticast(uri.toString())) {
            throw IOException("Invalid multicast destination")
        }
        transferInitializing(dataSpec)
        try {
            val group = InetAddress.getByName(uri.host)
            val manager = app.getSystemService(ConnectivityManager::class.java)
            val network = manager?.activeNetwork
            val nic = network?.let { manager.getLinkProperties(it)?.interfaceName }
                ?.let(NetworkInterface::getByName)
            if (network != null && manager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                wifiLock = app.getSystemService(WifiManager::class.java)?.createMulticastLock("ktv:live")
                wifiLock?.acquire()
            }
            val receiver = MulticastSocket(null)
            socket = receiver
            receiver.reuseAddress = true
            receiver.receiveBufferSize = 1024 * 1024
            receiver.soTimeout = 250
            // Different channels often use the same port. Filter by destination as well as port.
            receiver.bind(InetSocketAddress(group, uri.port))
            receiver.joinGroup(InetSocketAddress(group, uri.port), nic)
            cursor = 0
            limit = 0
            address = uri
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        } catch (e: Exception) {
            close()
            throw IOException("Cannot join IPTV multicast group", e)
        }
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val receiver = socket ?: throw IOException("Multicast closed")
        if (cursor == limit) {
            val deadline = minOf(deadlineMs, SystemClock.elapsedRealtime() + 3000)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                if (SystemClock.elapsedRealtime() >= deadline) throw SocketTimeoutException("No IPTV transport stream")
                packet.length = buffer.size
                try {
                    receiver.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (!payload.parse(buffer, packet.length)) continue
                cursor = payload.start
                limit = payload.end
                break
            }
        }
        val size = minOf(length, limit - cursor)
        buffer.copyInto(target, offset, cursor, cursor + size)
        cursor += size
        bytesTransferred(size)
        return size
    }

    override fun close() {
        // Closing the socket also leaves its multicast group.
        val receiver = socket
        val lock = wifiLock
        socket = null
        wifiLock = null
        try {
            receiver?.close()
        } finally {
            try {
                if (lock?.isHeld == true) lock.release()
            } finally {
                if (address != null) {
                    address = null
                    transferEnded()
                }
            }
        }
    }
}
