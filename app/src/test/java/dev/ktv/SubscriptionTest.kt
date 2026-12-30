package dev.ktv

import dev.ktv.data.SubscriptionStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubscriptionTest {
    @Test fun invalidUpdateLeavesLastGoodCacheIntact() {
        val store = SubscriptionStore(RuntimeEnvironment.getApplication())
        val responses = listOf("体育,http://localhost/first.m3u8", "<html>unavailable</html>")
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                responses.forEach { response ->
                    server.accept().use { client ->
                        val reader = client.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) { /* skip request */ }
                        val bytes = response.toByteArray()
                        client.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                        }
                    }
                }
            }
            val url = "http://127.0.0.1:${server.localPort}/list"
            val first = store.fetch(url)
            assertThrows(IllegalArgumentException::class.java) { store.fetch(url) }
            assertEquals(first.updatedAt, store.read().updatedAt)
            assertEquals("体育", store.read().channels.single().name)
            store.clear()
            assertTrue(store.read().channels.isEmpty())
            responder.join(2000)
        }
    }
}
