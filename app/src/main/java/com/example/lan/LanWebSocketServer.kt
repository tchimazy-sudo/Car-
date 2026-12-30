package com.example.lan

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val WS_GUID = "258EAFA5-E914-47DA-95C5-C5AB0C85B17C"
private const val MAX_FRAME_BYTES = 262_144 // 256 KB safety cap

/**
 * Lightweight RFC 6455 WebSocket server on pure Kotlin sockets.
 * Avoids heavy external server dependencies and supports up to [maxClients] remote peers.
 */
class LanWebSocketServer(
    val port: Int = 7777,
    private val maxClients: Int = 5, // Host is player 0 -> max 6 players total
    private val onClientConnected: (clientId: String) -> Unit,
    private val onClientMessage: (clientId: String, text: String) -> Unit,
    private val onClientDisconnected: (clientId: String) -> Unit,
    private val onServerError: (String) -> Unit,
) {
    private class ClientSession(
        val id: String,
        val socket: Socket,
        val out: OutputStream,
    ) {
        val writeLock = Any()
        val alive = AtomicBoolean(true)

        fun sendText(text: String) {
            if (!alive.get()) return
            val payload = text.toByteArray(StandardCharsets.UTF_8)
            sendFrame(0x1, payload)
        }

        fun sendPong(payload: ByteArray) {
            if (!alive.get()) return
            sendFrame(0xA, payload)
        }

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            val len = payload.size
            val frame = ByteArrayOutputStream(len + 10)
            frame.write(0x80 or (opcode and 0x0F))
            when {
                len <= 125 -> frame.write(len)
                len <= 65_535 -> {
                    frame.write(126)
                    frame.write((len ushr 8) and 0xFF)
                    frame.write(len and 0xFF)
                }
                else -> {
                    frame.write(127)
                    for (shift in 56 downTo 0 step 8) {
                        frame.write(((len.toLong() ushr shift) and 0xFF).toInt())
                    }
                }
            }
            frame.write(payload)
            val bytes = frame.toByteArray()
            synchronized(writeLock) {
                runCatching {
                    out.write(bytes)
                    out.flush()
                }.onFailure {
                    alive.set(false)
                }
            }
        }

        fun close() {
            alive.set(false)
            runCatching { socket.close() }
        }
    }

    private val running = AtomicBoolean(false)
    private val idCounter = AtomicInteger(1)
    private val clients = ConcurrentHashMap<String, ClientSession>()
    private val executor = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
            executor.execute { acceptLoop(ss) }
            true
        } catch (e: Exception) {
            running.set(false)
            onServerError("Port $port unavailable: ${e.message ?: "bind error"}")
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        clients.values.forEach { it.close() }
        clients.clear()
        executor.shutdownNow()
    }

    fun broadcast(text: String, excludeClientId: String? = null) {
        if (!running.get()) return
        val dead = mutableListOf<String>()
        clients.forEach { (id, session) ->
            if (id != excludeClientId) {
                if (session.alive.get()) {
                    executor.execute { session.sendText(text) }
                } else {
                    dead.add(id)
                }
            }
        }
        dead.forEach { removeClient(it) }
    }

    fun sendTo(clientId: String, text: String) {
        val session = clients[clientId] ?: return
        executor.execute { session.sendText(text) }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            val socket = try {
                ss.accept()
            } catch (_: Exception) {
                break
            }
            if (!running.get()) {
                runCatching { socket.close() }
                break
            }
            if (clients.size >= maxClients) {
                runCatching { socket.close() }
                continue
            }
            socket.tcpNoDelay = true
            socket.soTimeout = 0
            executor.execute { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        var session: ClientSession? = null
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()

            val key = readHandshakeKey(input) ?: run {
                out.write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            val accept = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).toByteArray(StandardCharsets.ISO_8859_1)),
                Base64.NO_WRAP,
            )
            val response = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
            }
            out.write(response.toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()

            val id = "p${idCounter.getAndIncrement()}"
            session = ClientSession(id, socket, out)
            clients[id] = session
            onClientConnected(id)

            val fragBuffer = ByteArrayOutputStream()
            while (running.get() && session.alive.get()) {
                val b0 = input.read()
                if (b0 == -1) break
                val b1 = input.read()
                if (b1 == -1) break

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()

                when (payloadLen) {
                    126L -> {
                        val hi = readExactByte(input)
                        val lo = readExactByte(input)
                        payloadLen = ((hi shl 8) or lo).toLong()
                    }
                    127L -> {
                        payloadLen = 0L
                        for (i in 0 until 8) {
                            payloadLen = (payloadLen shl 8) or readExactByte(input).toLong()
                        }
                    }
                }

                if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) break

                val maskKey = if (masked) ByteArray(4) { readExactByte(input).toByte() } else null
                val payload = ByteArray(payloadLen.toInt())
                readFully(input, payload)
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }

                when (opcode) {
                    0x8 -> break // Close
                    0x9 -> session.sendPong(payload) // Ping -> Pong
                    0xA -> Unit // Pong
                    0x1 -> { // Text frame
                        if (fin) {
                            onClientMessage(id, String(payload, StandardCharsets.UTF_8))
                        } else {
                            fragBuffer.reset()
                            fragBuffer.write(payload)
                        }
                    }
                    0x0 -> { // Continuation
                        if (fragBuffer.size() + payload.size <= MAX_FRAME_BYTES) {
                            fragBuffer.write(payload)
                            if (fin) {
                                onClientMessage(id, String(fragBuffer.toByteArray(), StandardCharsets.UTF_8))
                                fragBuffer.reset()
                            }
                        } else {
                            break
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Peer dropped or socket closed
        } finally {
            session?.let { removeClient(it.id) } ?: runCatching { socket.close() }
        }
    }

    private fun removeClient(id: String) {
        val removed = clients.remove(id)
        if (removed != null) {
            removed.close()
            onClientDisconnected(id)
        }
    }

    private fun readHandshakeKey(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (sb.length < 8192) {
            val c = input.read()
            if (c == -1) return null
            sb.append(c.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && c == '\n'.code) {
                break
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = c
        }
        val lines = sb.toString().split("\r\n")
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                if (name == "sec-websocket-key") {
                    return line.substring(colon + 1).trim()
                }
            }
        }
        return null
    }

    private fun readExactByte(input: BufferedInputStream): Int {
        val b = input.read()
        if (b == -1) throw EOFException("Unexpected EOF")
        return b
    }

    private fun readFully(input: BufferedInputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n == -1) throw EOFException("Unexpected EOF")
            offset += n
        }
    }
}
