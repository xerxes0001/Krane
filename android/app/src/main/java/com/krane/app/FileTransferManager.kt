package com.krane.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.OutputStream
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.spec.SecretKeySpec

/*
 * Moves files between Krane devices.
 *
 * Friend transfers try a direct WebRTC link first (see DirectTransferManager)
 * and only fall back to the relay when no direct path can be established.
 * Relayed friend transfers are end-to-end encrypted with an ephemeral
 * ECDH P-256 key and AES-256-GCM chunks; the relay never sees plaintext.
 * The relay fallback is limited to 2 GB per file — larger files need a
 * direct link. Incoming files are written to Downloads/Krane (MediaStore on
 * Android 10+) after checking free space.
 */
class FileTransferManager(private val context: Context) {

    enum class State { RUNNING, COMPLETED, FAILED, CANCELED }
    enum class Channel { DIRECT, RELAY, RELAY_ENCRYPTED }

    data class Update(
        val rowId: String,
        val id: String,
        val name: String,
        val incoming: Boolean,
        val bytes: Long,
        val total: Long,
        val state: State,
        val channel: Channel = Channel.RELAY,
        val error: String? = null
    )

    var onUpdate: ((Update) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val direct = DirectTransferManager(context, this)
    private var relay: RelayClient? = null

    private class Outgoing(
        val uri: Uri,
        val name: String,
        val total: Long,
        val encrypted: Boolean
    ) {
        var keyPair: KeyPair? = null
        var key: SecretKeySpec? = null
    }

    private class Incoming(
        val name: String,
        val total: Long,
        val stream: OutputStream,
        val mediaUri: Uri?,
        val file: File?,
        val partFile: File?
    ) {
        var bytes = 0L
        var lastUpdate = 0L
        var key: SecretKeySpec? = null
        var publicKey: String? = null
        var channel: Channel = Channel.RELAY
    }

    private val outgoing = ConcurrentHashMap<String, Outgoing>()
    private val incoming = ConcurrentHashMap<String, Incoming>()
    private val pendingAccepts = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val canceled = ConcurrentHashMap.newKeySet<String>()

    fun attach(relay: RelayClient) {
        this.relay = relay
        relay.onFileOffered = { id, name, size, pub -> scope.launch { acceptOffer(id, name, size, pub) } }
        relay.onFileAccepted = { id, pub -> scope.launch { handleAccept(id, pub) } }
        relay.onFileChunk = { id, payload -> scope.launch { writeChunk(id, payload) } }
        relay.onFileCompleted = { id, _ -> scope.launch { finishIncoming(id) } }
        relay.onFileCanceled = { id, reason -> scope.launch { abort(id, reason) } }
        direct.attach(relay)
    }

    fun sendFiles(relay: RelayClient, uris: List<Uri>, to: String? = null, peerPlatform: String? = null) {
        if (!relay.isConnected) {
            postStatus(if (to.isNullOrEmpty()) "Go online and pair with your PC first." else "Go online first to send files.")
            return
        }

        scope.launch {
            for (uri in uris) sendOne(relay, uri, to, peerPlatform)
        }
    }

    fun abortAll(reason: String) {
        direct.abortAll(reason)
        scope.launch {
            for (id in incoming.keys.toList()) {
                abort(id, reason)
            }
            pendingAccepts.values.forEach { it.complete(false) }
            pendingAccepts.clear()
            outgoing.clear()
            canceled.clear()
        }
    }

    fun shutdown() {
        direct.shutdown()
        for (transfer in incoming.values) {
            runCatching { transfer.stream.close() }
            deleteDestination(transfer)
        }
        incoming.clear()
        outgoing.clear()
        pendingAccepts.clear()
        canceled.clear()
        scope.cancel()
        dispatcher.close()
    }

    // OUTGOING

    private suspend fun sendOne(relay: RelayClient, uri: Uri, to: String?, peerPlatform: String?) {
        val meta = queryMeta(uri)
        if (meta == null) {
            postStatus("Could not read one of the chosen files.")
            return
        }

        val (name, rawTotal) = meta
        val total = rawTotal.coerceAtLeast(0)
        val rowId = newId()
        val directCapable = !to.isNullOrEmpty() && peerPlatform == "android"

        if (directCapable) {
            val directId = newId()
            emit(Update(rowId, directId, name, false, 0, total, State.RUNNING, Channel.DIRECT))
            postStatus("Trying a direct link to your friend...")

            val result = direct.send(relay, to!!, directId, uri, name, total) { sent ->
                emit(Update(rowId, directId, name, false, sent, total, State.RUNNING, Channel.DIRECT))
            }

            when (result) {
                DirectResult.COMPLETED -> {
                    emit(Update(rowId, directId, name, false, total, total, State.COMPLETED, Channel.DIRECT))
                    postStatus("Sent $name directly — no relay used.")
                    return
                }

                DirectResult.FAILED -> {
                    emit(
                        Update(
                            rowId, directId, name, false, 0, total, State.FAILED, Channel.DIRECT,
                            "The direct link dropped."
                        )
                    )
                    postStatus("The direct link dropped while sending $name.")
                    return
                }

                DirectResult.NO_CONNECTION -> {
                    if (total > RELAY_FILE_LIMIT) {
                        emit(
                            Update(
                                rowId, directId, name, false, 0, total, State.FAILED, Channel.DIRECT,
                                "No direct link — over 2 GB."
                            )
                        )
                        postStatus(
                            "Couldn't open a direct link. $name is over 2 GB, so it can't go through " +
                                "the relay — try the same Wi-Fi or another network."
                        )
                        return
                    }
                    postStatus("No direct link — sending $name through the relay (encrypted).")
                }
            }
        }

        if (!relay.isConnected) {
            val relayId = newId()
            emit(Update(rowId, relayId, name, false, 0, total, State.FAILED, Channel.RELAY, "Not connected."))
            postStatus("Connection lost before sending $name.")
            return
        }

        sendViaRelay(relay, rowId, newId(), uri, name, total, to, peerPlatform)
    }

    private suspend fun sendViaRelay(
        relay: RelayClient,
        rowId: String,
        id: String,
        uri: Uri,
        name: String,
        total: Long,
        to: String?,
        peerPlatform: String?
    ) {
        val encrypt = !to.isNullOrEmpty() && peerPlatform == "android"
        val channel = if (encrypt) Channel.RELAY_ENCRYPTED else Channel.RELAY
        val transfer = Outgoing(uri, name, total, encrypt)
        if (encrypt) transfer.keyPair = TransferCrypto.newKeyPair()

        pendingAccepts[id] = CompletableDeferred()
        outgoing[id] = transfer

        emit(Update(rowId, id, name, false, 0, total, State.RUNNING, channel))

        var sent = 0L

        try {
            val pub = transfer.keyPair?.let { TransferCrypto.encodePublicKey(it) }
            relay.sendFileOffer(id, name, total, to, pub)

            val accepted = withTimeoutOrNull(15_000) { pendingAccepts[id]?.await() } ?: false
            if (!accepted) {
                emit(
                    Update(
                        rowId, id, name, false, 0, total, State.FAILED, channel,
                        "The other device did not accept."
                    )
                )
                postStatus("$name: the other device did not accept.")
                return
            }

            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not open the file.")

            input.use { stream ->
                val buffer = ByteArray(CHUNK_SIZE)
                var last = 0L

                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue

                    if (id in canceled) throw IllegalStateException("Canceled by the other device.")

                    while (relay.queuedBytes() > MAX_QUEUED_BYTES) delay(10)

                    val key = transfer.key
                    if (key != null) {
                        val sealed = TransferCrypto.encrypt(key, id, buffer, read)
                        relay.sendFileChunk(id, sealed, sealed.size)
                    } else {
                        relay.sendFileChunk(id, buffer, read)
                    }
                    sent += read

                    val now = System.currentTimeMillis()
                    if (now - last >= PROGRESS_INTERVAL_MS || sent == total) {
                        last = now
                        emit(Update(rowId, id, name, false, sent, total, State.RUNNING, channel))
                    }
                }
            }

            relay.sendFileComplete(id, sent)
            emit(Update(rowId, id, name, false, sent, total, State.COMPLETED, channel))
            postStatus(if (encrypt) "Sent $name through the relay (encrypted)." else "Sent $name.")
        } catch (e: Exception) {
            val wasCanceled = id in canceled
            if (!wasCanceled) {
                runCatching { relay.cancelFile(id, e.message ?: "error") }
            }
            emit(
                Update(
                    rowId, id, name, false, sent, total,
                    if (wasCanceled) State.CANCELED else State.FAILED,
                    channel,
                    if (wasCanceled) null else e.message ?: "Transfer failed."
                )
            )
            postStatus(if (wasCanceled) "Transfer of $name was canceled." else "Sending $name failed.")
        } finally {
            outgoing.remove(id)
            pendingAccepts.remove(id)
            canceled.remove(id)
        }
    }

    // INCOMING

    private fun acceptOffer(id: String, rawName: String, size: Long, e2ePub: String?) {
        if (incoming.containsKey(id)) return

        val name = sanitize(rawName)
        val total = size.coerceAtLeast(0)
        val encrypted = !e2ePub.isNullOrEmpty()

        try {
            checkSpace(total)
            val transfer = openDestination(name, total)
            if (encrypted) {
                val pair = TransferCrypto.newKeyPair()
                transfer.key = TransferCrypto.deriveKey(pair.private, TransferCrypto.decodePublicKey(e2ePub!!), id)
                transfer.publicKey = TransferCrypto.encodePublicKey(pair)
            }
            transfer.channel = if (encrypted) Channel.RELAY_ENCRYPTED else Channel.RELAY
            incoming[id] = transfer

            emit(Update(id, id, name, true, 0, total, State.RUNNING, transfer.channel))
            postStatus(if (encrypted) "Receiving $name (encrypted relay)..." else "Receiving $name...")
            relay?.acceptFile(id, transfer.publicKey)
        } catch (e: Exception) {
            emit(
                Update(
                    id, id, name, true, 0, total, State.FAILED,
                    if (encrypted) Channel.RELAY_ENCRYPTED else Channel.RELAY,
                    e.message ?: "Cannot save file."
                )
            )
            postStatus("Cannot save $name: ${e.message ?: "not enough space"}.")
            runCatching { relay?.cancelFile(id, "Cannot save file") }
        }
    }

    private fun handleAccept(id: String, pub: String?) {
        val transfer = outgoing[id]
        if (transfer != null && transfer.encrypted) {
            try {
                val pair = transfer.keyPair ?: throw IllegalStateException("Missing key pair.")
                val peer = pub ?: throw IllegalStateException("Missing peer key.")
                transfer.key = TransferCrypto.deriveKey(pair.private, TransferCrypto.decodePublicKey(peer), id)
            } catch (e: Exception) {
                canceled.add(id)
                pendingAccepts.remove(id)?.complete(false)
                postStatus("Could not set up encryption with the other device.")
                return
            }
        }
        pendingAccepts[id]?.complete(true)
    }

    fun beginDirectIncoming(id: String, rawName: String, size: Long): Boolean {
        if (incoming.containsKey(id)) return false

        val name = sanitize(rawName)
        val total = size.coerceAtLeast(0)

        return try {
            checkSpace(total)
            val transfer = openDestination(name, total)
            transfer.channel = Channel.DIRECT
            incoming[id] = transfer

            emit(Update(id, id, name, true, 0, total, State.RUNNING, Channel.DIRECT))
            postStatus("Receiving $name over a direct link...")
            true
        } catch (e: Exception) {
            emit(
                Update(
                    id, id, name, true, 0, total, State.FAILED, Channel.DIRECT,
                    e.message ?: "Cannot save file."
                )
            )
            postStatus("Cannot save $name: ${e.message ?: "not enough space"}.")
            false
        }
    }

    fun writeDirectChunk(id: String, payload: ByteArray) {
        scope.launch { writeChunk(id, payload) }
    }

    fun finishDirectIncoming(id: String) {
        scope.launch { finishIncoming(id) }
    }

    fun failDirectIncoming(id: String, reason: String) {
        scope.launch { abort(id, reason) }
    }

    private fun writeChunk(id: String, payload: ByteArray) {
        val transfer = incoming[id] ?: return

        try {
            val data = transfer.key?.let { TransferCrypto.decrypt(it, id, payload) } ?: payload
            transfer.stream.write(data)
            transfer.bytes += data.size

            val now = System.currentTimeMillis()
            if (now - transfer.lastUpdate >= PROGRESS_INTERVAL_MS) {
                transfer.lastUpdate = now
                emit(
                    Update(
                        id, id, transfer.name, true, transfer.bytes, transfer.total,
                        State.RUNNING, transfer.channel
                    )
                )
            }
        } catch (e: Exception) {
            incoming.remove(id)
            runCatching { transfer.stream.close() }
            deleteDestination(transfer)
            emit(
                Update(
                    id, id, transfer.name, true, transfer.bytes, transfer.total,
                    State.FAILED, transfer.channel, e.message ?: "Write failed."
                )
            )
            postStatus("Receiving ${transfer.name} failed.")
            if (transfer.channel != Channel.DIRECT) {
                runCatching { relay?.cancelFile(id, "Receiver failed") }
            }
        }
    }

    private fun finishIncoming(id: String) {
        val transfer = incoming.remove(id) ?: return

        try {
            transfer.stream.flush()
            transfer.stream.close()

            if (transfer.mediaUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                context.contentResolver.update(transfer.mediaUri, values, null, null)
            }

            if (transfer.partFile != null && transfer.file != null) {
                transfer.partFile.renameTo(transfer.file)
            }

            emit(
                Update(
                    id, id, transfer.name, true, transfer.bytes, transfer.total,
                    State.COMPLETED, transfer.channel
                )
            )
            postStatus("Received ${transfer.name} — saved to Downloads/Krane.")
        } catch (e: Exception) {
            deleteDestination(transfer)
            emit(
                Update(
                    id, id, transfer.name, true, transfer.bytes, transfer.total,
                    State.FAILED, transfer.channel, e.message
                )
            )
            postStatus("Receiving ${transfer.name} failed.")
        }
    }

    private fun abort(id: String, reason: String) {
        canceled.add(id)
        pendingAccepts.remove(id)?.complete(false)
        outgoing.remove(id)

        val transfer = incoming.remove(id) ?: return
        runCatching { transfer.stream.close() }
        deleteDestination(transfer)

        emit(
            Update(
                id, id, transfer.name, true, transfer.bytes, transfer.total,
                State.CANCELED, transfer.channel, reason.ifBlank { null }
            )
        )
        postStatus("Transfer of ${transfer.name} was canceled.")
    }

    private fun openDestination(name: String, total: Long): Incoming {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Krane")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create the download.")
            val stream = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open the download.")

            return Incoming(name, total, stream, uri, null, null)
        }

        @Suppress("DEPRECATION")
        val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        val dir = File(baseDir, "Krane")
        dir.mkdirs()

        val file = uniqueFile(dir, name)
        val part = File(dir, file.name + ".krane-part")

        return Incoming(name, total, part.outputStream(), null, file, part)
    }

    private fun checkSpace(total: Long) {
        if (total <= 0) return

        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        @Suppress("DEPRECATION")
        val stats = StatFs(dir.path)
        if (stats.availableBytes < total + SPACE_MARGIN_BYTES) {
            throw IllegalStateException("Not enough free space.")
        }
    }

    private fun deleteDestination(transfer: Incoming) {
        transfer.mediaUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        transfer.partFile?.let { runCatching { it.delete() } }
    }

    private fun queryMeta(uri: Uri): Pair<String, Long>? {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0) ?: "File"
                val size = if (cursor.isNull(1)) -1L else cursor.getLong(1)
                return name to size
            }
        }
        return null
    }

    private fun sanitize(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file" }
        val cleaned = base.map { if (it in "\\/:*?\"<>|") '_' else it }.joinToString("")
        return cleaned.take(200).ifBlank { "file" }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate

        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""

        var index = 1
        while (true) {
            candidate = File(dir, "$stem ($index)$extension")
            if (!candidate.exists()) return candidate
            index++
        }
    }

    private fun mimeOf(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

    private fun emit(update: Update) {
        main.post { onUpdate?.invoke(update) }
    }

    private fun postStatus(message: String) {
        main.post { onStatus?.invoke(message) }
    }

    private companion object {
        const val CHUNK_SIZE = 64 * 1024
        const val MAX_QUEUED_BYTES = 4L * 1024 * 1024
        const val PROGRESS_INTERVAL_MS = 120L
        const val RELAY_FILE_LIMIT = 2L * 1024 * 1024 * 1024
        const val SPACE_MARGIN_BYTES = 64L * 1024 * 1024
    }
}
