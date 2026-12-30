package com.example.lan

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Coordinates Wi-Fi LAN multiplayer between Kotlin (WebSocket server/client + NSD discovery)
 * and the Three.js WebView game via JSON event messages.
 */
class LanMultiplayerManager(
    context: Context,
    private val emitToWebView: (jsonEvent: String) -> Unit,
) {
    companion object {
        const val GAME_PORT = 7777
        private const val CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val discovery = LanDiscoveryManager(
        context = context,
        onRoomsChanged = { rooms ->
            val arr = JSONArray()
            rooms.forEach { r ->
                arr.put(
                    JSONObject()
                        .put("name", r.serviceName)
                        .put("code", r.roomCode)
                        .put("ip", r.hostIp)
                        .put("port", r.port),
                )
            }
            emit(JSONObject().put("type", "rooms").put("rooms", arr))
        },
        onStatus = { status ->
            emit(JSONObject().put("type", "status").put("message", status))
        },
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private var server: LanWebSocketServer? = null
    private var clientWs: WebSocket? = null
    private var isHost = false

    private fun emit(obj: JSONObject) {
        val text = obj.toString()
        mainHandler.post { emitToWebView(text) }
    }

    private fun generateRoomCode(): String {
        return buildString(4) {
            repeat(4) { append(CODE_CHARS[Random.nextInt(CODE_CHARS.length)]) }
        }
    }

    fun startHost(playerName: String) {
        stopAll()
        isHost = true
        val roomCode = generateRoomCode()
        val ip = discovery.getLocalWifiIp()

        val wsServer = LanWebSocketServer(
            port = GAME_PORT,
            maxClients = 5,
            onClientConnected = { clientId ->
                emit(JSONObject().put("type", "peer_connected").put("peerId", clientId))
            },
            onClientMessage = { clientId, text ->
                emit(
                    JSONObject()
                        .put("type", "peer_message")
                        .put("peerId", clientId)
                        .put("payload", text),
                )
            },
            onClientDisconnected = { clientId ->
                emit(JSONObject().put("type", "peer_disconnected").put("peerId", clientId))
            },
            onServerError = { msg ->
                emit(JSONObject().put("type", "error").put("message", msg))
            },
        )
        if (!wsServer.start()) {
            isHost = false
            return
        }
        server = wsServer
        discovery.registerHost(roomCode, GAME_PORT)

        emit(
            JSONObject()
                .put("type", "host_started")
                .put("code", roomCode)
                .put("ip", ip)
                .put("port", GAME_PORT)
                .put("playerName", playerName),
        )
    }

    fun startDiscovery() {
        stopDiscovery()
        discovery.startDiscovery()
    }

    fun stopDiscovery() {
        discovery.stopDiscovery()
    }

    fun joinHost(hostIpRaw: String, port: Int = GAME_PORT) {
        stopAll()
        isHost = false
        val cleanIp = hostIpRaw
            .trim()
            .removePrefix("ws://")
            .substringBefore("/")
            .substringBefore(":")
        if (cleanIp.isBlank()) {
            emit(JSONObject().put("type", "error").put("message", "Enter a valid host IP address."))
            return
        }

        val url = "ws://$cleanIp:$port"
        emit(JSONObject().put("type", "status").put("message", "Connecting to $cleanIp:$port..."))

        val req = Request.Builder().url(url).build()
        clientWs = httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    emit(
                        JSONObject()
                            .put("type", "connected")
                            .put("ip", cleanIp)
                            .put("port", port),
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    emit(JSONObject().put("type", "host_message").put("payload", text))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    emit(JSONObject().put("type", "disconnected").put("reason", "Host disconnected"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    emit(
                        JSONObject()
                            .put("type", "error")
                            .put("message", "Could not connect to $cleanIp:$port"),
                    )
                }
            },
        )
    }

    fun send(payload: String, targetPeerId: String = "") {
        if (isHost) {
            val s = server ?: return
            if (targetPeerId.isNotBlank()) {
                s.sendTo(targetPeerId, payload)
            } else {
                s.broadcast(payload)
            }
        } else {
            clientWs?.send(payload)
        }
    }

    fun stopAll() {
        discovery.stopAll()
        server?.stop()
        server = null
        clientWs?.close(1000, "Left game")
        clientWs = null
        isHost = false
    }

    fun destroy() {
        stopAll()
        httpClient.dispatcher.executorService.shutdown()
    }
}
