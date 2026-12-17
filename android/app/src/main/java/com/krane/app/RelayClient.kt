package com.krane.app

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder

/*
 * WebSocket client for the Krane relay.
 * Sends clipboard text to the paired room and reports incoming
 * clipboard content, presence updates and connection changes.
 * All callbacks are delivered on the main thread.
 */
class RelayClient {

    private val client = OkHttpClient()
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null

    var onConnected: ((Boolean) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null
    var onClipboard: ((String) -> Unit)? = null

    fun connect(serverUrl: String, room: String, deviceName: String) {
        disconnect()

        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/ws?room=${enc(room)}&device=${enc(deviceName)}&role=android"

        main.post { onStatus?.invoke("Connecting to $base...") }

        val request = Request.Builder().url(url).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    onConnected?.invoke(true)
                    onStatus?.invoke("Connected. Copy on either device to share.")
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return
                }

                when (json.optString("type")) {
                    "clipboard" -> {
                        val content = json.optString("text")
                        if (content.isNotEmpty()) {
                            main.post { onClipboard?.invoke(content) }
                        }
                    }
                    "presence" -> {
                        val message = json.optString("message")
                        if (message.isNotEmpty()) {
                            main.post { onStatus?.invoke(message) }
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post {
                    onConnected?.invoke(false)
                    onStatus?.invoke("Connection failed: ${t.message ?: "unknown error"}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post {
                    onConnected?.invoke(false)
                    onStatus?.invoke("Disconnected.")
                }
            }
        })
    }

    fun sendClipboard(text: String) {
        val json = JSONObject()
            .put("type", "clipboard")
            .put("text", text)
        socket?.send(json.toString())
    }

    fun disconnect() {
        socket?.close(1000, "bye")
        socket = null
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
