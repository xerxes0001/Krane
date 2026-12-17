package com.krane.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/*
 * Moves files between Krane devices.
 * Outgoing: streamed in 64 KiB chunks straight from the content resolver.
 * Incoming: written to Downloads/Krane (MediaStore on Android 10+).
 * No cloud storage is involved; bytes only pass through the relay.
 */
class FileTransferManager(private val context: Context) {

    enum class State { RUNNING, COMPLETED, FAILED, CANCELED }

    data class Update(
        val id: String,
        val name: String,
        val incoming: Boolean,
        val bytes: Long,
        val total: Long,
        val state: State,
        val error: String? = null
    )

    var onUpdate: ((Update) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private class Outgoing(val uri: Uri, val name: String, val total: Long)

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
    }

    private val outgoing = ConcurrentHashMap<String, Outgoing>()
    private val incoming = ConcurrentHashMap<String, Incoming>()
    private val pendingAccepts = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val canceled = ConcurrentHashMap.newKeySet<String>()

    fun attach(relay: RelayClient) {
        relay.onFileOffered = { id, name, size -> scope.launch { acceptOffer(relay, id, name, size) } }
        relay.onFileAccepted = { id -> pendingAccepts[id]?.complete(true) }
        relay.onFileChunk = { id, payload -> scope.launch { writeChunk(id, payload) } }
        relay.onFileCompleted = { id, _ -> scope.launch { finishIncoming(id) } }
        relay.onFileCanceled = { id, reason -> scope.launch { abort(id, reason) } }
    }

    fun sendFiles(relay: RelayClient, uris: List<Uri>, to: String? = null) {
        if (!relay.isConnected) {
            postStatus(if (to.isNullOrEmpty()) "Connect your PC first." else "Connect first to send files.")
            return
        }

        scope.launch {
            for (uri in uris) sendOne(relay, uri, to)
        }
    }

    fun abortAll(reason: String) {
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

    private suspend fun sendOne(relay: RelayClient, uri: Uri, to: String?) {
        val meta = queryMeta(uri)
        if (meta == null) {
            postStatus("Could not read one of the chosen files.")
            return
        }

        val (name, rawTotal) = meta
        val total = rawTotal.coerceAtLeast(0)
        val id = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

        pendingAccepts[id] = CompletableDeferred()
        outgoing[id] = Outgoing(uri, name, total)

        emit(Update(id, name, false, 0, total, State.RUNNING))

        var sent = 0L

        try {
            relay.sendFileOffer(id, name, total, to)

            val accepted = withTimeoutOrNull(15_000) { pendingAccepts[id]?.await() } ?: false
            if (!accepted) {
                emit(Update(id, name, false, 0, total, State.FAILED, "The other device did not accept."))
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

                    relay.sendFileChunk(id, buffer, read)
                    sent += read

                    val now = System.currentTimeMillis()
                    if (now - last >= PROGRESS_INTERVAL_MS || sent == total) {
                        last = now
                        emit(Update(id, name, false, sent, total, State.RUNNING))
                    }
                }
            }

            relay.sendFileComplete(id, sent)
            emit(Update(id, name, false, sent, total, State.COMPLETED))
            postStatus("Sent $name.")
        } catch (e: Exception) {
            val wasCanceled = id in canceled
            if (!wasCanceled) {
                runCatching { relay.cancelFile(id, e.message ?: "error") }
            }
            emit(
                Update(
                    id, name, false, sent, total,
                    if (wasCanceled) State.CANCELED else State.FAILED,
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

    private fun acceptOffer(relay: RelayClient, id: String, rawName: String, size: Long) {
        if (incoming.containsKey(id)) return

        val name = sanitize(rawName)
        val total = size.coerceAtLeast(0)

        try {
            val transfer = openDestination(name, total)
            incoming[id] = transfer
            emit(Update(id, name, true, 0, total, State.RUNNING))
            postStatus("Receiving $name...")
            relay.acceptFile(id)
        } catch (e: Exception) {
            emit(Update(id, name, true, 0, total, State.FAILED, e.message ?: "Cannot save file."))
            postStatus("Cannot save $name.")
            runCatching { relay.cancelFile(id, "Cannot save file") }
        }
    }

    private fun writeChunk(id: String, payload: ByteArray) {
        val transfer = incoming[id] ?: return

        try {
            transfer.stream.write(payload)
            transfer.bytes += payload.size

            val now = System.currentTimeMillis()
            if (now - transfer.lastUpdate >= PROGRESS_INTERVAL_MS) {
                transfer.lastUpdate = now
                emit(Update(id, transfer.name, true, transfer.bytes, transfer.total, State.RUNNING))
            }
        } catch (e: Exception) {
            incoming.remove(id)
            runCatching { transfer.stream.close() }
            deleteDestination(transfer)
            emit(Update(id, transfer.name, true, transfer.bytes, transfer.total, State.FAILED, e.message))
            postStatus("Receiving ${transfer.name} failed.")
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

            emit(Update(id, transfer.name, true, transfer.bytes, transfer.total, State.COMPLETED))
            postStatus("Received ${transfer.name} — saved to Downloads/Krane.")
        } catch (e: Exception) {
            deleteDestination(transfer)
            emit(Update(id, transfer.name, true, transfer.bytes, transfer.total, State.FAILED, e.message))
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

        emit(Update(id, transfer.name, true, transfer.bytes, transfer.total, State.CANCELED, reason.ifBlank { null }))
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
    }
}
