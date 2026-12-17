package com.krane.app

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.URLEncoder

/*
 * WebSocket client for the Krane relay.
 * Sends clipboard text and file chunks to the paired room and reports
 * incoming content, presence updates and connection changes.
 * All callbacks are delivered on the main thread.
 *
 * File chunks are binary frames whose first 16 bytes are the ASCII
 * transfer id, followed by the payload (see docs/PROTOCOL.md).
 */
class RelayClient {

    private val client = OkHttpClient()
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    var onConnected: ((Boolean) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null
    var onClipboard: ((String) -> Unit)? = null

    var onFileOffered: ((String, String, Long) -> Unit)? = null
    var onFileAccepted: ((String) -> Unit)? = null
    var onFileCompleted: ((String, Long) -> Unit)? = null
    var onFileCanceled: ((String, String) -> Unit)? = null
    var onFileChunk: ((String, ByteArray) -> Unit)? = null

    fun connect(serverUrl: String, room: String, deviceName: String) {
        disconnect()

        val base = serverUrl.trim().trimEnd('/')
        val url = "$base/ws?room=${enc(room)}&device=${enc(deviceName)}&role=android"

        main.post { onStatus?.invoke("Connecting to $base...") }

        val request = Request.Builder().url(url).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                main.post {
                    onConnected?.invoke(true)
                    onStatus?.invoke("Connected. Copy or send files to share.")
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

                    "presence", "error" -> {
                        val message = json.optString("message")
                        if (message.isNotEmpty()) {
                            main.post { onStatus?.invoke(message) }
                        }
                    }

                    "file-offer" -> {
                        val id = json.optString("id")
                        val name = json.optString("name")
                        val size = json.optLong("size", -1)
                        if (id.isNotEmpty()) {
                            main.post { onFileOffered?.invoke(id, name, size) }
                        }
                    }

                    "file-accept" -> {
                        val id = json.optString("id")
                        if (id.isNotEmpty()) {
                            main.post { onFileAccepted?.invoke(id) }
                        }
                    }

                    "file-complete" -> {
                        val id = json.optString("id")
                        val size = json.optLong("size", -1)
                        if (id.isNotEmpty()) {
                            main.post { onFileCompleted?.invoke(id, size) }
                        }
                    }

                    "file-cancel" -> {
                        val id = json.optString("id")
                        val reason = json.optString("reason")
                        if (id.isNotEmpty()) {
                            main.post { onFileCanceled?.invoke(id, reason) }
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size <= 16) return

                val id = bytes.substring(0, 16).utf8()
                val payload = bytes.substring(16).toByteArray()

                main.post { onFileChunk?.invoke(id, payload) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                main.post {
                    onConnected?.invoke(false)
                    onStatus?.invoke("Connection failed: ${t.message ?: "unknown error"}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected = false
                main.post {
                    onConnected?.invoke(false)
                    onStatus?.invoke("Disconnected.")
                }
            }
        })
    }

    fun sendClipboard(text: String) {
        sendJson(JSONObject().put("type", "clipboard").put("text", text))
    }

    fun sendFileOffer(id: String, name: String, size: Long) {
        sendJson(JSONObject().put("type", "file-offer").put("id", id).put("name", name).put("size", size))
    }

    fun acceptFile(id: String) {
        sendJson(JSONObject().put("type", "file-accept").put("id", id))
    }

    fun sendFileComplete(id: String, size: Long) {
        sendJson(JSONObject().put("type", "file-complete").put("id", id).put("size", size))
    }

    fun cancelFile(id: String, reason: String) {
        sendJson(JSONObject().put("type", "file-cancel").put("id", id).put("reason", reason))
    }

    fun sendFileChunk(id: String, payload: ByteArray, count: Int) {
        val frame = ByteArray(16 + count)
        val idBytes = id.padEnd(16).substring(0, 16).toByteArray(Charsets.US_ASCII)
        System.arraycopy(idBytes, 0, frame, 0, 16)
        System.arraycopy(payload, 0, frame, 16, count)
        socket?.send(frame.toByteString())
    }

    /** Bytes queued on the outgoing WebSocket buffer (used for backpressure). */
    fun queuedBytes(): Long = socket?.queueSize() ?: 0L

    fun disconnect() {
        isConnected = false
        socket?.close(1000, "bye")
        socket = null
    }

    private fun sendJson(json: JSONObject) {
        socket?.send(json.toString())
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
