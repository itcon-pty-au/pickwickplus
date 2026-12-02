package io.pickwick.plus.data

import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One-shot LAN transfer of a [BoardConfig] envelope, phone → TV. No Android
 * types anywhere in this file: the JVM tests run the real protocol over
 * loopback sockets, which is the whole test story for this layer.
 *
 * Wire format (DataInput/DataOutput framing):
 *   request  = writeInt(byte length) + UTF-8 `{"code":"1234","config":{...}}`
 *   response = writeInt(byte length) + UTF-8 `{"ok":true}` or
 *              `{"ok":false,"error":"bad code"|"too large"|"invalid"}`
 */
internal object ConfigProtocol {
    /**
     * Well above any real envelope (a huge board is tens of KB), well below
     * anything that hurts a TV's heap. The length prefix is what makes the
     * cap enforceable BEFORE the body is buffered.
     */
    const val MAX_PAYLOAD_BYTES = 5 * 1024 * 1024

    /** Responses are a few dozen bytes; anything bigger is not our peer. */
    const val MAX_RESPONSE_BYTES = 64 * 1024

    const val SOCKET_TIMEOUT_MS = 15_000

    /**
     * Wrong-code attempts before the session gives up. The code is what keeps
     * a random LAN device (or a kid mashing guesses on a second phone) from
     * replacing the TV's board — unlimited tries against a 4-digit code would
     * make it decorative.
     */
    const val MAX_WRONG_CODES = 5

    fun respond(output: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun ok(): JSONObject = JSONObject().put("ok", true)

    fun error(reason: String): JSONObject = JSONObject().put("ok", false).put("error", reason)
}

/**
 * The TV side: listens on an ephemeral port (read [port], show it via NSD or
 * on screen alongside [expectedCode]), accepts connections sequentially on
 * its own background thread, and hands the first correctly-coded config to
 * [onConfig]. One successful import ends the session; the import screen
 * owning this must [close] it when dismissed.
 *
 * [onConfig] runs on the accept thread; it should apply synchronously and
 * throw on failure — the thrown case becomes an "invalid" rejection so the
 * phone shows an error instead of a false success.
 */
class ConfigReceiver(
    private val expectedCode: String,
    private val onConfig: (String) -> Unit
) : Closeable {

    private val serverSocket = ServerSocket(0)
    private val closed = AtomicBoolean(false)
    private val wrongCodes = AtomicInteger(0)

    val port: Int get() = serverSocket.localPort

    private val thread = Thread(::acceptLoop, "config-receiver").apply {
        isDaemon = true
        start()
    }

    private fun acceptLoop() {
        try {
            while (!closed.get()) {
                val socket = serverSocket.accept()
                try {
                    handle(socket)
                } catch (_: Exception) {
                    // A misbehaving client (garbage, truncation, timeout) costs
                    // that one connection, never the session.
                } finally {
                    runCatching { socket.close() }
                }
            }
        } catch (_: Exception) {
            // accept() throwing after close() is the normal shutdown path.
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = ConfigProtocol.SOCKET_TIMEOUT_MS
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())

        val length = input.readInt()
        if (length !in 1..ConfigProtocol.MAX_PAYLOAD_BYTES) {
            // Rejected on the prefix alone — the body is never allocated.
            ConfigProtocol.respond(output, ConfigProtocol.error("too large"))
            return
        }
        val body = ByteArray(length)
        input.readFully(body)

        val request = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
        val config = request?.optJSONObject("config")
        if (request == null || config == null) {
            ConfigProtocol.respond(output, ConfigProtocol.error("invalid"))
            return
        }

        if (request.optString("code") != expectedCode) {
            ConfigProtocol.respond(output, ConfigProtocol.error("bad code"))
            if (wrongCodes.incrementAndGet() >= ConfigProtocol.MAX_WRONG_CODES) close()
            return
        }

        try {
            onConfig(config.toString())
        } catch (_: Exception) {
            ConfigProtocol.respond(output, ConfigProtocol.error("invalid"))
            return
        }
        ConfigProtocol.respond(output, ConfigProtocol.ok())
        // One successful import per session — a second sender should get a
        // dead port, not a second silent board replacement.
        close()
    }

    /** Idempotent, callable from any thread. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
    }
}

sealed class SendResult {
    /** The TV validated and applied the config. */
    object Ok : SendResult()

    /** The TV answered but refused: "bad code", "too large", or "invalid". */
    data class Rejected(val error: String) : SendResult()

    /** No usable answer — connect failure, timeout, or a garbled response. */
    data class Failed(val message: String) : SendResult()
}

/**
 * The phone side. Blocking — call off the main thread. No retries: the user
 * retries by tapping again, which also re-reads the code they may have typoed.
 */
object ConfigSender {

    fun send(
        host: String,
        port: Int,
        code: String,
        configJson: String,
        timeoutMs: Int = ConfigProtocol.SOCKET_TIMEOUT_MS
    ): SendResult {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs

                // Parsing configJson here (rather than string-splicing) is what
                // guarantees the frame is one well-formed JSON document.
                val payload = JSONObject()
                    .put("code", code)
                    .put("config", JSONObject(configJson))
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                val output = DataOutputStream(socket.getOutputStream())
                output.writeInt(payload.size)
                output.write(payload)
                output.flush()

                val input = DataInputStream(socket.getInputStream())
                val length = input.readInt()
                if (length !in 1..ConfigProtocol.MAX_RESPONSE_BYTES) {
                    return SendResult.Failed("malformed response")
                }
                val body = ByteArray(length)
                input.readFully(body)
                val response = JSONObject(String(body, Charsets.UTF_8))
                if (response.optBoolean("ok")) {
                    SendResult.Ok
                } else {
                    SendResult.Rejected(response.optString("error", "unknown"))
                }
            }
        } catch (e: Exception) {
            SendResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }
}
