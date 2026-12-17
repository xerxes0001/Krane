package com.krane.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class DirectResult { COMPLETED, NO_CONNECTION, FAILED }

/*
 * Direct phone-to-phone file transfer over a WebRTC data channel.
 *
 * The relay is only used to carry a few signaling messages (offer, answer and
 * ICE candidates) between linked friends. File bytes go straight from one
 * phone to the other with DTLS encryption. STUN is used to discover public
 * addresses; there is deliberately no TURN server, so networks that block
 * peer-to-peer traffic will not get a direct link and the caller falls back
 * to the (encrypted, 2 GB limited) relay path.
 */
class DirectTransferManager(
    private val context: Context,
    private val files: FileTransferManager
) {
    private val main = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, Session>()
    private val factoryLock = Any()
    private var factory: PeerConnectionFactory? = null

    private class Session(
        val id: String,
        val peerId: String,
        val incoming: Boolean,
        val name: String,
        val total: Long
    ) {
        var relay: RelayClient? = null
        @Volatile var pc: PeerConnection? = null
        @Volatile var channel: DataChannel? = null
        val connected = CompletableDeferred<Boolean>()
        val pendingIce = ArrayList<IceCandidate>()
        @Volatile var remoteSet = false
        @Volatile var done = false
        var timeout: Runnable? = null
    }

    fun attach(relay: RelayClient) {
        relay.onRtcOffer = { id, from, name, size, sdp -> onOffer(relay, id, from, name, size, sdp) }
        relay.onRtcAnswer = { id, sdp -> onAnswer(id, sdp) }
        relay.onRtcIce = { id, candidate, mid, index -> onIce(id, candidate, mid, index) }
    }

    // SENDER

    suspend fun send(
        relay: RelayClient,
        to: String,
        id: String,
        uri: Uri,
        name: String,
        total: Long,
        onProgress: (Long) -> Unit
    ): DirectResult {
        val session = Session(id, to, false, name, total)
        session.relay = relay
        sessions[id] = session

        val pc = createPeerConnection(session) ?: run {
            cleanup(session)
            return DirectResult.NO_CONNECTION
        }

        val channel = pc.createDataChannel(CHANNEL_LABEL, DataChannel.Init())
        session.channel = channel
        channel.registerObserver(channelObserver(session))

        val offerSent = CompletableDeferred<Boolean>()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        relay.sendRtcOffer(id, to, name, total, sdp.description)
                        offerSent.complete(true)
                    }

                    override fun onSetFailure(reason: String) {
                        offerSent.complete(false)
                    }

                    override fun onCreateSuccess(sdp: SessionDescription) {}
                    override fun onCreateFailure(reason: String) {}
                }, sdp)
            }

            override fun onCreateFailure(reason: String) {
                offerSent.complete(false)
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(reason: String) {}
        }, MediaConstraints())

        if (withTimeoutOrNull(5_000) { offerSent.await() } != true) {
            cleanup(session)
            return DirectResult.NO_CONNECTION
        }

        val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { session.connected.await() } ?: false
        if (!connected) {
            cleanup(session)
            return DirectResult.NO_CONNECTION
        }

        val input = try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        } ?: run {
            cleanup(session)
            return DirectResult.FAILED
        }

        var sent = 0L
        var lastUpdate = 0L

        try {
            input.use { stream ->
                val buffer = ByteArray(CHUNK_BYTES)

                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue

                    while (channel.bufferedAmount() > MAX_BUFFERED_BYTES) {
                        if (channel.state() != DataChannel.State.OPEN) return DirectResult.FAILED
                        delay(10)
                    }

                    if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(buffer, 0, read), true))) {
                        return DirectResult.FAILED
                    }

                    sent += read
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate >= PROGRESS_INTERVAL_MS) {
                        lastUpdate = now
                        onProgress(sent)
                    }
                }
            }

            channel.send(
                DataChannel.Buffer(ByteBuffer.wrap(END_MARKER.toByteArray(Charsets.UTF_8)), false)
            )
            onProgress(sent)

            val deadline = System.currentTimeMillis() + FLUSH_TIMEOUT_MS
            while (channel.bufferedAmount() > 0 && System.currentTimeMillis() < deadline) delay(20)
            delay(400)

            return DirectResult.COMPLETED
        } catch (e: Exception) {
            return DirectResult.FAILED
        } finally {
            cleanup(session)
        }
    }

    // RECEIVER

    private fun onOffer(relay: RelayClient, id: String, from: String, name: String, size: Long, sdp: String) {
        if (id.isEmpty() || from.isEmpty() || sessions.containsKey(id)) return
        if (!files.beginDirectIncoming(id, name, size)) return

        val session = Session(id, from, true, name, size)
        session.relay = relay
        sessions[id] = session

        val pc = createPeerConnection(session) ?: run {
            cleanup(session)
            files.failDirectIncoming(id, "Could not start the direct link.")
            return
        }

        scheduleTimeout(session)

        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                session.remoteSet = true
                drainIce(session)

                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(answer: SessionDescription) {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                relay.sendRtcAnswer(id, from, answer.description)
                            }

                            override fun onSetFailure(reason: String) {
                                abortIncoming(session, "The direct link failed.")
                            }

                            override fun onCreateSuccess(sdp: SessionDescription) {}
                            override fun onCreateFailure(reason: String) {}
                        }, answer)
                    }

                    override fun onCreateFailure(reason: String) {
                        abortIncoming(session, "The direct link failed.")
                    }

                    override fun onSetSuccess() {}
                    override fun onSetFailure(reason: String) {}
                }, MediaConstraints())
            }

            override fun onSetFailure(reason: String) {
                abortIncoming(session, "The direct link failed.")
            }

            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onCreateFailure(reason: String) {}
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    private fun onAnswer(id: String, sdp: String) {
        val session = sessions[id] ?: return
        if (session.incoming) return
        val pc = session.pc ?: return

        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                session.remoteSet = true
                drainIce(session)
            }

            override fun onSetFailure(reason: String) {
                session.connected.complete(false)
            }

            override fun onCreateSuccess(sdp: SessionDescription) {}
            override fun onCreateFailure(reason: String) {}
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun onIce(id: String, candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        val session = sessions[id] ?: return
        val ice = IceCandidate(sdpMid, sdpMLineIndex, candidate)

        if (session.remoteSet) {
            runCatching { session.pc?.addIceCandidate(ice) }
        } else {
            synchronized(session.pendingIce) { session.pendingIce.add(ice) }
        }
    }

    private fun drainIce(session: Session) {
        val pending = synchronized(session.pendingIce) {
            val copy = ArrayList(session.pendingIce)
            session.pendingIce.clear()
            copy
        }
        for (candidate in pending) {
            runCatching { session.pc?.addIceCandidate(candidate) }
        }
    }

    // PEER CONNECTION

    private fun createPeerConnection(session: Session): PeerConnection? {
        val peerFactory = ensureFactory() ?: return null

        val config = PeerConnection.RTCConfiguration(STUN_SERVERS).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                if (state == PeerConnection.IceConnectionState.FAILED) failConnection(session)
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
                if (state == PeerConnection.PeerConnectionState.FAILED) failConnection(session)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}

            override fun onIceCandidate(candidate: IceCandidate) {
                val relay = session.relay ?: return
                relay.sendRtcIce(
                    session.id,
                    session.peerId,
                    candidate.sdp,
                    candidate.sdpMid ?: "",
                    candidate.sdpMLineIndex
                )
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}

            override fun onDataChannel(channel: DataChannel) {
                if (!session.incoming || session.channel != null) {
                    runCatching { channel.dispose() }
                    return
                }
                session.channel = channel
                channel.registerObserver(channelObserver(session))
                if (channel.state() == DataChannel.State.OPEN) cancelTimeout(session)
            }

            override fun onRenegotiationNeeded() {}
        }

        return try {
            peerFactory.createPeerConnection(config, observer)?.also { session.pc = it }
        } catch (e: Exception) {
            null
        }
    }

    private fun channelObserver(session: Session) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}

        override fun onStateChange() {
            val channel = session.channel ?: return
            when (channel.state()) {
                DataChannel.State.OPEN -> {
                    cancelTimeout(session)
                    session.connected.complete(true)
                }

                DataChannel.State.CLOSED -> {
                    if (session.incoming) {
                        if (!session.done) abortIncoming(session, "The direct link closed.")
                    } else {
                        session.connected.complete(false)
                    }
                }

                else -> {}
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (!session.incoming || session.done) return

            cancelTimeout(session)
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)

            if (buffer.binary) {
                files.writeDirectChunk(session.id, bytes)
            } else {
                val type = runCatching {
                    JSONObject(String(bytes, Charsets.UTF_8)).optString("type")
                }.getOrNull()

                if (type == "done") {
                    session.done = true
                    files.finishDirectIncoming(session.id)
                    cleanup(session)
                }
            }
        }
    }

    private fun failConnection(session: Session) {
        session.connected.complete(false)
        if (session.incoming && !session.done) {
            abortIncoming(session, "The direct link failed.")
        }
    }

    private fun abortIncoming(session: Session, reason: String) {
        if (session.done) return
        session.done = true
        files.failDirectIncoming(session.id, reason)
        cleanup(session)
    }

    private fun scheduleTimeout(session: Session) {
        val runnable = Runnable {
            if (!session.done) {
                session.connected.complete(false)
                if (session.incoming) abortIncoming(session, "The direct link timed out.")
            }
        }
        session.timeout = runnable
        main.postDelayed(runnable, INCOMING_TIMEOUT_MS)
    }

    private fun cancelTimeout(session: Session) {
        session.timeout?.let { main.removeCallbacks(it) }
        session.timeout = null
    }

    private fun cleanup(session: Session) {
        sessions.remove(session.id, session)
        cancelTimeout(session)

        main.post {
            val channel = session.channel
            val pc = session.pc
            session.channel = null
            session.pc = null

            runCatching { channel?.unregisterObserver() }
            runCatching { channel?.close() }
            runCatching { channel?.dispose() }
            runCatching { pc?.close() }
            runCatching { pc?.dispose() }
        }
    }

    fun abortAll(reason: String) {
        for (session in sessions.values.toList()) {
            if (session.incoming) {
                abortIncoming(session, reason)
            } else {
                session.connected.complete(false)
                cleanup(session)
            }
        }
    }

    fun shutdown() {
        abortAll("Connection closed.")
        synchronized(factoryLock) {
            runCatching { factory?.dispose() }
            factory = null
        }
    }

    private fun ensureFactory(): PeerConnectionFactory? = synchronized(factoryLock) {
        factory ?: try {
            if (initialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
            }
            PeerConnectionFactory.builder()
                .setOptions(PeerConnectionFactory.Options())
                .createPeerConnectionFactory()
                .also { factory = it }
        } catch (e: Exception) {
            null
        }
    }

    private companion object {
        val initialized = AtomicBoolean(false)
        const val CHANNEL_LABEL = "krane-file"
        const val CHUNK_BYTES = 16 * 1024
        const val MAX_BUFFERED_BYTES = 4L * 1024 * 1024
        const val CONNECT_TIMEOUT_MS = 12_000L
        const val INCOMING_TIMEOUT_MS = 25_000L
        const val FLUSH_TIMEOUT_MS = 5_000L
        const val PROGRESS_INTERVAL_MS = 120L
        const val END_MARKER = "{\"type\":\"done\"}"

        val STUN_SERVERS: List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
    }
}
