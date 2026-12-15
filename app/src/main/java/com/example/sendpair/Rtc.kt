package com.example.sendpair

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import org.webrtc.*
import java.io.*
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class Obs(val onOk: (SessionDescription?) -> Unit, val onErr: (String?) -> Unit) : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription?) = onOk(d)
    override fun onSetSuccess() = onOk(null)
    override fun onCreateFailure(e: String?) = onErr(e)
    override fun onSetFailure(e: String?) = onErr(e)
}

/**
 * Alada network-er jonno: WebRTC DataChannel. STUN diye NAT-er bhetor diye direct path khuje (hole punching),
 * file jay phone theke phone-e (DTLS encrypted). Direct path na pele TURN relay (niche config).
 */
object Rtc {
    private const val CHUNK = 16_000
    private const val T_HEADER = 1
    private const val T_DATA = 2
    private const val T_END = 3
    private const val T_DONE = 4
    private const val T_ACK = 5

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(Hub.ctx).createInitializationOptions()
        )
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    /** STUN free. TURN = fallback jokhon direct connection hoy na (CGNAT/strict NAT). Nijer TURN dile beshi reliable. */
    private val iceServers: List<PeerConnection.IceServer> by lazy {
        listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder(
                listOf("turn:openrelay.metered.ca:80", "turn:openrelay.metered.ca:443", "turn:openrelay.metered.ca:443?transport=tcp")
            ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer()
        )
    }

    private class Sess(val sid: String, val peer: Peer) {
        lateinit var pc: PeerConnection
        @Volatile var dc: DataChannel? = null
        val gathered = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()
        val acked = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        fun close() {
            runCatching { dc?.close() }
            runCatching { pc.close() }
            runCatching { inbox.close() }
            closed.complete(Unit)
        }
    }

    private val sessions = ConcurrentHashMap<String, Sess>()

    // ---------- signaling theke ashā message ----------
    fun onSignal(peer: Peer, m: JSONObject) {
        val sid = m.optString("sid")
        when (m.optString("type")) {
            "offer" -> Hub.scope.launch { answerOffer(peer, sid, m.getString("sdp")) }
            "answer" -> sessions[sid]?.answer?.complete(m.getString("sdp"))
        }
    }

    // ---------- helpers ----------
    private fun newPc(s: Sess): PeerConnection {
        val cfg = PeerConnection.RTCConfiguration(iceServers)
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        return factory.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onSignalingChange(st: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(st: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(st: PeerConnection.IceGatheringState?) {
                if (st == PeerConnection.IceGatheringState.COMPLETE) s.gathered.complete(Unit)
            }
            override fun onIceCandidate(c: IceCandidate?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(m: MediaStream?) {}
            override fun onRemoveStream(m: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onConnectionChange(st: PeerConnection.PeerConnectionState?) {
                if (st == PeerConnection.PeerConnectionState.FAILED || st == PeerConnection.PeerConnectionState.CLOSED)
                    s.closed.complete(Unit)
            }
            override fun onDataChannel(ch: DataChannel) {
                s.dc = ch
                observe(s, ch)
                if (ch.state() == DataChannel.State.OPEN) s.open.complete(Unit)
                Hub.scope.launch { consume(s, ch) }
            }
        })!!
    }

    private fun observe(s: Sess, ch: DataChannel) {
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {
                val st = ch.state()
                if (st == DataChannel.State.OPEN) s.open.complete(Unit)
                if (st == DataChannel.State.CLOSED) { s.inbox.close(); s.closed.complete(Unit) }
            }
            override fun onMessage(b: DataChannel.Buffer) {
                val bytes = ByteArray(b.data.remaining()); b.data.get(bytes)
                if (bytes.isNotEmpty() && bytes[0].toInt() == T_ACK) s.acked.complete(Unit) else s.inbox.trySend(bytes)
            }
        })
    }

    private fun frame(type: Int, payload: ByteArray = ByteArray(0), len: Int = payload.size): DataChannel.Buffer {
        val b = ByteBuffer.allocate(1 + len)
        b.put(type.toByte()); b.put(payload, 0, len); b.flip()
        return DataChannel.Buffer(b, true)
    }

    private fun push(dc: DataChannel, buf: DataChannel.Buffer) {
        if (!dc.send(buf)) throw IOException("Data channel-e pathano gelo na")
    }

    private suspend fun throttle(s: Sess, dc: DataChannel) {
        var waited = 0
        while (dc.bufferedAmount() > 1_000_000) {
            if (s.closed.isCompleted) throw IOException("Connection chhere gese")
            delay(5); waited += 5
            if (waited > 30_000) throw IOException("Transfer atke gese")
        }
    }

    private suspend fun PeerConnection.makeOffer(): SessionDescription = suspendCancellableCoroutine { c ->
        createOffer(Obs({ c.resume(it!!) }, { c.resumeWithException(IOException("offer: $it")) }), MediaConstraints())
    }
    private suspend fun PeerConnection.makeAnswer(): SessionDescription = suspendCancellableCoroutine { c ->
        createAnswer(Obs({ c.resume(it!!) }, { c.resumeWithException(IOException("answer: $it")) }), MediaConstraints())
    }
    private suspend fun PeerConnection.setLocal(d: SessionDescription) = suspendCancellableCoroutine<Unit> { c ->
        setLocalDescription(Obs({ c.resume(Unit) }, { c.resumeWithException(IOException("setLocal: $it")) }), d)
    }
    private suspend fun PeerConnection.setRemote(d: SessionDescription) = suspendCancellableCoroutine<Unit> { c ->
        setRemoteDescription(Obs({ c.resume(Unit) }, { c.resumeWithException(IOException("setRemote: $it")) }), d)
    }

    private fun fileInfo(uri: Uri): Pair<String, Long> {
        val cr = Hub.ctx.contentResolver
        var name = "file"; var size = -1L
        cr.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
            }
        }
        if (size < 0) size = cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        if (size < 0) throw IOException("$name er size jana jayni")
        return name to size
    }

    // ---------- SENDER ----------
    suspend fun sendFiles(peer: Peer, uris: List<Uri>) {
        val sid = UUID.randomUUID().toString().replace("-", "").take(12)
        val s = Sess(sid, peer)
        sessions[sid] = s
        val secret = Net.unhex(peer.secret)
        val cr = Hub.ctx.contentResolver
        try {
            Hub.status.value = "Internet diye ${peer.name} er sathe connect korchi..."
            s.pc = newPc(s)
            val dc = s.pc.createDataChannel("f", DataChannel.Init())
            s.dc = dc
            observe(s, dc)

            val offer = s.pc.makeOffer()
            s.pc.setLocal(offer)
            withTimeoutOrNull(6000) { s.gathered.await() }
            Signal.publish(secret, JSONObject().put("type", "offer").put("sid", sid)
                .put("sdp", s.pc.localDescription.description))

            val ans = try { withTimeout(45_000) { s.answer.await() } }
            catch (e: TimeoutCancellationException) { throw IOException("${peer.name} internet-e nai (ba SendPair chalu nai)") }
            s.pc.setRemote(SessionDescription(SessionDescription.Type.ANSWER, ans))
            try { withTimeout(30_000) { s.open.await() } }
            catch (e: TimeoutCancellationException) { throw IOException("Direct connection hoyni (duijon-i strict NAT/mobile data-e thakle hote pare)") }

            uris.forEachIndexed { i, uri ->
                val (name, size) = fileInfo(uri)
                val hb = ByteArrayOutputStream()
                DataOutputStream(hb).apply { writeUTF(name); writeLong(size); flush() }
                push(dc, frame(T_HEADER, hb.toByteArray()))
                cr.openInputStream(uri)!!.use { ins ->
                    val buf = ByteArray(CHUNK); var sent = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        throttle(s, dc)
                        push(dc, frame(T_DATA, buf, n))
                        sent += n
                        Hub.progress.value = if (size == 0L) 1f else sent.toFloat() / size
                        Hub.status.value = "Internet diye pathachhi (${i + 1}/${uris.size}): $name"
                    }
                }
                push(dc, frame(T_END))
            }
            push(dc, frame(T_DONE))
            try { withTimeout(60_000) { s.acked.await() } }
            catch (e: TimeoutCancellationException) { throw IOException("Receiver confirm kore nai") }
        } finally {
            s.close(); sessions.remove(sid)
        }
    }

    // ---------- RECEIVER ----------
    private suspend fun answerOffer(peer: Peer, sid: String, sdp: String) {
        val s = Sess(sid, peer)
        if (sessions.putIfAbsent(sid, s) != null) return
        try {
            Hub.status.value = "${peer.name} internet diye connect korchhe..."
            s.pc = newPc(s)
            s.pc.setRemote(SessionDescription(SessionDescription.Type.OFFER, sdp))
            val ans = s.pc.makeAnswer()
            s.pc.setLocal(ans)
            withTimeoutOrNull(6000) { s.gathered.await() }
            Signal.publish(Net.unhex(peer.secret), JSONObject().put("type", "answer").put("sid", sid)
                .put("sdp", s.pc.localDescription.description))
            withTimeout(40_000) { s.open.await() }
            s.closed.await()
        } catch (e: Exception) {
            Hub.status.value = "Remote receive fail: ${e.message}"
        } finally {
            s.close(); sessions.remove(sid)
        }
    }

    private suspend fun consume(s: Sess, ch: DataChannel) {
        val cr = Hub.ctx.contentResolver
        var os: OutputStream? = null
        var uri: Uri? = null
        var cv = ContentValues()
        var size = 0L; var got = 0L; var count = 0; var name = ""
        try {
            for (m in s.inbox) {
                when (m[0].toInt()) {
                    T_HEADER -> {
                        val d = DataInputStream(ByteArrayInputStream(m, 1, m.size - 1))
                        name = d.readUTF().substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|]"), "_").ifBlank { "file" }
                        size = d.readLong(); got = 0
                        cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.RELATIVE_PATH, "Download/SendPair")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Save korte parlam na")
                        os = cr.openOutputStream(uri!!)
                    }
                    T_DATA -> {
                        os!!.write(m, 1, m.size - 1); got += m.size - 1
                        Hub.progress.value = if (size == 0L) 1f else got.toFloat() / size
                        Hub.status.value = "${s.peer.name} theke nichhi (internet): $name"
                    }
                    T_END -> {
                        os?.close(); os = null
                        cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
                        cr.update(uri!!, cv, null, null)
                        uri = null; count++
                    }
                    T_DONE -> {
                        ch.send(frame(T_ACK))
                        Hub.status.value = "${s.peer.name} theke $count ti file peyechi (Downloads/SendPair)"
                        Hub.progress.value = -1f
                        delay(2000)
                        return
                    }
                }
            }
        } catch (e: Exception) {
            Hub.status.value = "Receive error: ${e.message}"
            Hub.progress.value = -1f
        } finally {
            runCatching { os?.close() }
            uri?.let { runCatching { cr.delete(it, null, null) } } // adha file thakle felo
            s.close()
        }
    }
}
