package io.pickwick.plus

import io.pickwick.plus.data.ConfigReceiver
import io.pickwick.plus.data.ConfigSender
import io.pickwick.plus.data.SendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The real protocol over real loopback sockets — this file is why
 * ConfigTransfer must stay free of Android types.
 */
class ConfigTransferTest {

    private val config = """{"format":1,"board":[]}"""
    private val host = "127.0.0.1"

    private fun send(port: Int, code: String, json: String = config): SendResult =
        ConfigSender.send(host, port, code, json, timeoutMs = 3000)

    /**
     * close() runs inside the receiver's handler just after the response is
     * flushed, so a sender can observe its answer a moment before the port
     * actually dies — poll briefly instead of asserting on the first connect.
     */
    private fun assertPortDies(port: Int, code: String) {
        val deadline = System.currentTimeMillis() + 3000
        var result: SendResult
        do {
            result = send(port, code)
        } while (result !is SendResult.Failed && System.currentTimeMillis() < deadline)
        assertTrue("expected the session to be closed, got $result", result is SendResult.Failed)
    }

    @Test
    fun happyPathAppliesConfigAndCloses() {
        val received = AtomicReference<String>()
        val latch = CountDownLatch(1)
        ConfigReceiver("1234") { received.set(it); latch.countDown() }.use { receiver ->
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            // Key order after a JSONObject round-trip is not contractual —
            // compare content, not the exact string.
            val delivered = org.json.JSONObject(received.get())
            assertEquals(1, delivered.getInt("format"))
            assertEquals(0, delivered.getJSONArray("board").length())
            // One successful import per session.
            assertPortDies(receiver.port, "1234")
        }
    }

    @Test
    fun wrongCodeIsRejectedAndTheSessionStaysAlive() {
        val latch = CountDownLatch(1)
        ConfigReceiver("1234") { latch.countDown() }.use { receiver ->
            assertEquals(SendResult.Rejected("bad code"), send(receiver.port, "9999"))
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
            assertTrue(latch.await(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun fiveWrongCodesCloseTheSession() {
        val applied = CountDownLatch(1)
        ConfigReceiver("1234") { applied.countDown() }.use { receiver ->
            repeat(5) {
                assertEquals(SendResult.Rejected("bad code"), send(receiver.port, "0000"))
            }
            assertPortDies(receiver.port, "1234")
            // The lockout must not have let anything through.
            assertEquals(1L, applied.count)
        }
    }

    @Test
    fun oversizedPayloadIsRejectedOnThePrefixAlone() {
        ConfigReceiver("1234") { }.use { receiver ->
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, receiver.port), 3000)
                socket.soTimeout = 3000
                val output = DataOutputStream(socket.getOutputStream())
                // Claim 100MB; never send a byte of body. The receiver must
                // answer from the prefix, proving nothing was allocated.
                output.writeInt(100 * 1024 * 1024)
                output.flush()
                val input = DataInputStream(socket.getInputStream())
                val body = ByteArray(input.readInt())
                input.readFully(body)
                assertTrue(String(body, Charsets.UTF_8).contains("too large"))
            }
            // Session survives the oversized client.
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
        }
    }

    @Test
    fun garbageBytesGetInvalidAndTheSessionStaysAlive() {
        ConfigReceiver("1234") { }.use { receiver ->
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, receiver.port), 3000)
                socket.soTimeout = 3000
                val output = DataOutputStream(socket.getOutputStream())
                val garbage = "definitely not json".toByteArray(Charsets.UTF_8)
                output.writeInt(garbage.size)
                output.write(garbage)
                output.flush()
                val input = DataInputStream(socket.getInputStream())
                val body = ByteArray(input.readInt())
                input.readFully(body)
                assertTrue(String(body, Charsets.UTF_8).contains("invalid"))
            }
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
        }
    }

    @Test
    fun truncatedStreamDoesNotKillTheSessionThread() {
        ConfigReceiver("1234") { }.use { receiver ->
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, receiver.port), 3000)
                val output = DataOutputStream(socket.getOutputStream())
                // Promise 100 bytes, deliver 3, hang up mid-frame.
                output.writeInt(100)
                output.write(byteArrayOf(1, 2, 3))
                output.flush()
            }
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
        }
    }

    @Test
    fun callbackExceptionBecomesInvalidNotSuccess() {
        val calls = AtomicInteger(0)
        val receiver = ConfigReceiver("1234") {
            if (calls.incrementAndGet() == 1) throw IllegalArgumentException("bad config")
        }
        receiver.use {
            assertEquals(SendResult.Rejected("invalid"), send(receiver.port, "1234"))
            // The failed apply didn't consume the session.
            assertEquals(SendResult.Ok, send(receiver.port, "1234"))
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun closeMidListenIsCleanAndIdempotent() {
        val receiver = ConfigReceiver("1234") { }
        val port = receiver.port
        receiver.close()
        receiver.close()
        assertTrue(send(port, "1234") is SendResult.Failed)
    }
}
