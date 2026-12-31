package dev.ktv

import android.os.Looper
import dev.ktv.phone.PhoneServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.Socket
import java.util.concurrent.FutureTask

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneServerTest {
    private val local = InetAddress.getByName("127.0.0.1")

    @Test fun rejectsCrossOriginInvalidPinsAndExpiredCredentials() {
        var calls = 0
        val server = PhoneServer(local, "hello".toByteArray()) { calls++; JSONObject().put("ok", true) }
        server.start()
        val port = server.host.substringAfter(':').toInt()
        fun post(key: String, origin: String = server.origin, body: String = "{}"): String {
            val task = FutureTask {
                Socket(local, port).use { s ->
                    s.soTimeout = 3000
                    val req = "POST /api HTTP/1.1\r\nHost: ${server.host}\r\nOrigin: $origin\r\n" +
                        "Content-Type: application/json\r\nX-Ktv: $key\r\nContent-Length: ${body.length}\r\n\r\n$body"
                    s.getOutputStream().write(req.toByteArray())
                    s.getInputStream().bufferedReader().readText()
                }
            }
            Thread(task).start()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!task.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(2)
            }
            assertTrue(task.isDone)
            return task.get()
        }
        val key = server.link.substringAfter('#')
        val origin = server.origin
        val host = server.host
        try {
            assertTrue(post(key, "https://other.example").startsWith("HTTP/1.1 403"))
            assertTrue(post("000000").startsWith("HTTP/1.1 403"))
            assertTrue(post(server.pin).contains(key))
            assertTrue(post(server.pin).startsWith("HTTP/1.1 403"))
            assertTrue(post(key, body = "{bad}").contains("error"))
            assertEquals(0, calls)
            assertTrue(post(key).contains("\"ok\":true"))
            assertEquals(1, calls)
        } finally { server.close() }
        // Linux may finish a TCP handshake while the blocked accept() is unwinding.
        // Never accept an authenticated response in that window. Require actual refusal too.
        val deadline = System.nanoTime() + 2_000_000_000L
        var refused = false
        while (!refused && System.nanoTime() < deadline) {
            Socket().use { socket ->
                try {
                    socket.connect(InetSocketAddress(local, port), 500)
                } catch (_: ConnectException) {
                    refused = true
                    return@use
                }
                socket.soTimeout = 500
                try {
                    val request = "POST /api HTTP/1.1\r\nHost: $host\r\nOrigin: $origin\r\n" +
                        "Content-Type: application/json\r\nX-Ktv: $key\r\nContent-Length: 2\r\n\r\n{}"
                    socket.getOutputStream().write(request.toByteArray())
                    assertEquals(-1, socket.getInputStream().read())
                } catch (_: SocketException) {
                    // A reset while the peer closes is safe, but is not proof of refusal.
                }
            }
            if (!refused) Thread.sleep(10)
        }
        assertTrue("Server did not stop listening within two seconds", refused)
        assertEquals(1, calls)
    }

    @Test fun rejectDeeplyNestedInputButPermitBracketsInAPlaylist() {
        val raw = JSONObject().put("text", "[\"".repeat(100)).toString()
        assertEquals(200, PhoneServer.parseRequest(raw).getString("text").length)
        assertTrue(runCatching { PhoneServer.parseRequest("{\"a\":" + "[".repeat(10000) + "0" + "]".repeat(10000) + "}") }.isFailure)
    }
}
