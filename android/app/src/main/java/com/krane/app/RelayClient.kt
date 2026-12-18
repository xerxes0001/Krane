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
 * Sends clipboard text and file chunks to the paired room (or directly to a
 * linked friend) and reports incoming content, presence updates, friend list
 * changes and connection changes. All callbacks are delivered on the main thread.
 *
 * File chunks are binary frames whose first 16 bytes are the ASCII
 * transfer id, followed by the payload (see docs/PROTOCOL.md).
 */

data class FriendInfo(
    val id: String,
    val name: String,
    val online: Boolean,
    val platform: String = ""
)

data class FriendsSnapshot(
    val friends: List<FriendInfo> = emptyList(),
    val incoming: List<FriendInfo> = emptyList()
)

class RelayClient {

    private val client = OkHttpClient()
    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    var onConnected: ((Boolean) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null
    var onClipboard: ((String, String, Boolean) -> Unit)? = null

    var onFriends: ((FriendsSnapshot) -> Unit)? = null
    var onFriendRequest: ((String, String) -> Unit)? = null
    var onFriendRequested: ((String, String) -> Unit)? = null

    var onFileOffered: ((String, String, Long, String?) -> Unit)? = null
    var onFileAccepted: ((String, String?) -> Unit)? = null
    var onFileCompleted: ((String, Long) -> Unit)? = null
    var onFileCanceled: ((String, String) -> Unit)? = null
    var onFileChunk: ((String, ByteArray) -> Unit)? = null

    var onRtcOffer: ((String, String, String, Long, String) -> Unit)? = null
    var onRtcAnswer: ((String, String) -> Unit)? = null
    var onRtcIce: ((String, String, String, Int) -> Unit)? = null

    fun connect(
        serverUrl: String,
        room: String,
        deviceName: String,
        userId: String? = null,
        secret: String? = null,
        displayName: String? = null
    ) {
        disconnect()

        val base = normalizeServerUrl(serverUrl)
        var url = "$base/ws?room=${enc(room)}&device=${enc(deviceName)}&role=android"
        if (!userId.isNullOrEmpty()) {
            url += "&user=${enc(userId)}&secret=${enc(secret ?: "")}&name=${enc(displayName ?: deviceName)}"
        }

        main.post { onStatus?.invoke("Connecting to $base...") }

        val request = Request.Builder().url(url).build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== socket) return
                isConnected = true
                main.post {
                    if (socket === webSocket) {
                        onConnected?.invoke(true)
                        onStatus?.invoke("Connected. Copy or send files to share.")
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket) return
                val json = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return
                }

                when (json.optString("type")) {
                    "clipboard" -> {
                        val content = json.optString("text")
                        if (content.isNotEmpty()) {
                            val from = json.optString("from")
                            val direct = json.optBoolean("direct", false)
                            main.post { onClipboard?.invoke(content, from, direct) }
                        }
                    }

                    "friends" -> {
                        val snapshot = parseFriends(json)
                        main.post { onFriends?.invoke(snapshot) }
                    }

                    "friend-request" -> {
                        val from = json.optJSONObject("from")
                        val id = from?.optString("id").orEmpty()
                        if (id.isNotEmpty()) {
                            val name = from?.optString("name").orEmpty().ifEmpty { id }
                            main.post { onFriendRequest?.invoke(id, name) }
                        }
                    }

                    "friend-requested" -> {
                        val to = json.optJSONObject("to")
                        val id = to?.optString("id").orEmpty()
                        if (id.isNotEmpty()) {
                            val name = to?.optString("name").orEmpty().ifEmpty { id }
                            main.post { onFriendRequested?.invoke(id, name) }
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
                        val pub = json.optString("pub").takeIf { it.isNotEmpty() }
                        if (id.isNotEmpty()) {
                            main.post { onFileOffered?.invoke(id, name, size, pub) }
                        }
                    }

                    "file-accept" -> {
                        val id = json.optString("id")
                        val pub = json.optString("pub").takeIf { it.isNotEmpty() }
                        if (id.isNotEmpty()) {
                            main.post { onFileAccepted?.invoke(id, pub) }
                        }
                    }

                    "rtc-offer" -> {
                        val id = json.optString("id")
                        val from = json.optString("from")
                        val name = json.optString("name")
                        val size = json.optLong("size", -1)
                        val sdp = json.optString("sdp")
                        if (id.isNotEmpty() && sdp.isNotEmpty()) {
                            main.post { onRtcOffer?.invoke(id, from, name, size, sdp) }
                        }
                    }

                    "rtc-answer" -> {
                        val id = json.optString("id")
                        val sdp = json.optString("sdp")
                        if (id.isNotEmpty() && sdp.isNotEmpty()) {
                            main.post { onRtcAnswer?.invoke(id, sdp) }
                        }
                    }

                    "rtc-ice" -> {
                        val id = json.optString("id")
                        val candidate = json.optString("candidate")
                        val sdpMid = json.optString("sdpMid")
                        val lineIndex = json.optInt("sdpMLineIndex", 0)
                        if (id.isNotEmpty() && candidate.isNotEmpty()) {
                            main.post { onRtcIce?.invoke(id, candidate, sdpMid, lineIndex) }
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
                if (webSocket !== socket) return
                if (bytes.size <= 16) return

                val id = bytes.substring(0, 16).utf8()
                val payload = bytes.substring(16).toByteArray()

                main.post { onFileChunk?.invoke(id, payload) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== socket) return
                isConnected = false
                main.post {
                    if (socket === webSocket) {
                        onConnected?.invoke(false)
                        onStatus?.invoke(
                            "Connection failed: ${t.message ?: "unknown error"}. " +
                                "Is the relay running and reachable from this phone?"
                        )
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== socket) return
                isConnected = false
                main.post {
                    if (socket === webSocket) {
                        onConnected?.invoke(false)
                        onStatus?.invoke(
                            if (reason.isNotBlank()) "Disconnected: $reason" else "Disconnected."
                        )
                    }
                }
            }
        })
    }

    fun sendClipboard(text: String, to: String? = null) {
        val json = JSONObject().put("type", "clipboard").put("text", text)
        if (!to.isNullOrEmpty()) json.put("to", to)
        sendJson(json)
    }

    fun sendFileOffer(id: String, name: String, size: Long, to: String? = null, e2ePub: String? = null) {
        val json = JSONObject().put("type", "file-offer").put("id", id).put("name", name).put("size", size)
        if (!to.isNullOrEmpty()) json.put("to", to)
        if (!e2ePub.isNullOrEmpty()) json.put("e2e", "p256").put("pub", e2ePub)
        sendJson(json)
    }

    fun sendRtcOffer(id: String, to: String, name: String, size: Long, sdp: String) {
        sendJson(
            JSONObject()
                .put("type", "rtc-offer")
                .put("id", id)
                .put("to", to)
                .put("name", name)
                .put("size", size)
                .put("sdp", sdp)
        )
    }

    fun sendRtcAnswer(id: String, to: String, sdp: String) {
        sendJson(JSONObject().put("type", "rtc-answer").put("id", id).put("to", to).put("sdp", sdp))
    }

    fun sendRtcIce(id: String, to: String, candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        sendJson(
            JSONObject()
                .put("type", "rtc-ice")
                .put("id", id)
                .put("to", to)
                .put("candidate", candidate)
                .put("sdpMid", sdpMid)
                .put("sdpMLineIndex", sdpMLineIndex)
        )
    }

    fun sendFriendRequest(code: String) {
        sendJson(JSONObject().put("type", "friend-request").put("to", code))
    }

    fun acceptFriend(userId: String) {
        sendJson(JSONObject().put("type", "friend-accept").put("from", userId))
    }

    fun declineFriend(userId: String) {
        sendJson(JSONObject().put("type", "friend-decline").put("from", userId))
    }

    fun removeFriend(userId: String) {
        sendJson(JSONObject().put("type", "friend-remove").put("id", userId))
    }

    fun acceptFile(id: String, e2ePub: String? = null) {
        val json = JSONObject().put("type", "file-accept").put("id", id)
        if (!e2ePub.isNullOrEmpty()) json.put("e2e", "p256").put("pub", e2ePub)
        sendJson(json)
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
        val old = socket
        socket = null
        isConnected = false
        old?.close(1000, "bye")
        if (old != null) main.post { onConnected?.invoke(false) }
    }

    private fun sendJson(json: JSONObject) {
        socket?.send(json.toString())
    }

    private fun parseFriends(json: JSONObject): FriendsSnapshot {
        fun list(key: String): List<FriendInfo> {
            val array = json.optJSONArray(key) ?: return emptyList()
            val result = ArrayList<FriendInfo>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isEmpty()) continue
                result.add(
                    FriendInfo(
                        id = id,
                        name = item.optString("name").ifEmpty { id },
                        online = item.optBoolean("online", false),
                        platform = item.optString("platform")
                    )
                )
            }
            return result
        }
        return FriendsSnapshot(list("friends"), list("incoming"))
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        /** Accepts "192.168.1.5:5210", "ws://host:5210/" or "wss://..." and returns a clean ws(s) URL. */
        fun normalizeServerUrl(raw: String): String {
            var base = raw.trim().trimEnd('/')
            if (base.isNotEmpty() &&
                !base.startsWith("ws://", ignoreCase = true) &&
                !base.startsWith("wss://", ignoreCase = true)
            ) {
                base = "ws://$base"
            }
            return base
        }
    }
}
