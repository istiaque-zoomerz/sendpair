package com.example.sendpair

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class Session(val sock: Socket, val inp: DataInputStream, val out: DataOutputStream) : Closeable {
    override fun close() = runCatching { sock.close() }.let { }
}

object Net {
    private val rnd = SecureRandom()
    private const val MAGIC = "SP1"

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun nonce() = ByteArray(16).also { rnd.nextBytes(it) }

    fun mac(secret: ByteArray, vararg parts: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(secret, "HmacSHA256"))
        parts.forEach { m.update(it) }
        return m.doFinal()
    }

    // ---------------- CLIENT ----------------

    /** Connect + mutual authentication (shared secret diye HMAC challenge-response). */
    private fun connect(addr: Addr, secret: ByteArray, expectedId: String): Session {
        val s = Socket()
        s.connect(InetSocketAddress(addr.host, addr.port), 8000)
        s.soTimeout = 30_000
        val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 65536))
        val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
        try {
            val cn = nonce()
            out.writeUTF(MAGIC); out.writeUTF(Hub.store.myId); out.writeUTF(Hub.store.myName)
            out.write(cn); out.flush()

            val sid = inp.readUTF()
            if (sid.isEmpty()) throw IOException("Oi phone amake chine na (pair kora nai)")
            if (sid != expectedId) throw IOException("Vul device")
            val sn = ByteArray(16); inp.readFully(sn)
            val smac = ByteArray(32); inp.readFully(smac)
            if (!MessageDigest.isEqual(smac, mac(secret, cn, sn, "S".toByteArray())))
                throw IOException("Authentication fail (secret mile nai)")
            out.write(mac(secret, sn, cn, "C".toByteArray())); out.flush()
            if (!inp.readBoolean()) throw IOException("Authentication reject hoyeche")
            return Session(s, inp, out)
        } catch (e: Exception) {
            s.close(); throw e
        }
    }

    private suspend fun waitOnline(id: String): Addr {
        Hub.online.value[id]?.let { return it }
        return withTimeout(20_000) {
            while (Hub.online.value[id] == null) delay(300)
            Hub.online.value[id]!!
        }
    }

    /** QR scan korar por pairing. Age LAN-e try, na hole internet (signaling) diye. */
    suspend fun pairFromQr(text: String) {
        try {
            Hub.status.value = "QR porchi..."
            val j = JSONObject(text)
            val id = j.getString("id"); val name = j.getString("name"); val secretHex = j.getString("secret")
            val secret = unhex(secretHex)
            Hub.status.value = "$name ke khujchi..."
            val addr = withTimeoutOrNull(6000) {
                while (Hub.online.value[id] == null) delay(300)
                Hub.online.value[id]
            }
            var viaLan = false
            if (addr != null) {
                try {
                    connect(addr, secret, id).use { s -> s.out.writeInt(0); s.out.flush(); s.inp.readBoolean() }
                    viaLan = true
                } catch (e: Exception) { /* internet diye */ }
            }
            if (!viaLan) {
                Hub.status.value = "Internet diye pair request pathachhi..."
                Signal.publish(secret, JSONObject().put("type", "pair").put("name", Hub.store.myName))
            }
            Hub.addPeer(Peer(id, name, secretHex))
            Hub.status.value = if (viaLan) "Pair hoyeche: $name"
            else "Pair hoyeche: $name (oi phone-e internet thakle shey-o amake add kore nebe)"
        } catch (e: Exception) {
            Hub.status.value = "Pair fail: ${e.message}"
        }
    }

    /** Same network-e thakle LAN (fast), na hole / LAN fail korle internet (WebRTC). */
    suspend fun sendFiles(peer: Peer, uris: List<Uri>) {
        try {
            val addr = Hub.online.value[peer.id]
            if (addr != null) {
                try {
                    sendLan(addr, peer, uris)
                    Hub.status.value = "Pathano shesh: ${uris.size} ti file (same network)"
                    return
                } catch (e: Exception) {
                    Hub.status.value = "LAN-e hoyni, internet diye cheshta korchi..."
                }
            }
            Rtc.sendFiles(peer, uris)
            Hub.status.value = "Pathano shesh: ${uris.size} ti file (internet)"
        } catch (e: Exception) {
            Hub.status.value = "Send fail: ${e.message}"
        } finally {
            Hub.progress.value = -1f
        }
    }

    private fun sendLan(addr: Addr, peer: Peer, uris: List<Uri>) {
        val cr = Hub.ctx.contentResolver
        Hub.status.value = "${peer.name} er sathe connect hochhe (same network)..."
        connect(addr, unhex(peer.secret), peer.id).use { s ->
            s.out.writeInt(uris.size)
            uris.forEachIndexed { i, uri ->
                var name = "file"; var size = -1L
                cr.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                        c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
                    }
                }
                if (size < 0) size = cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
                if (size < 0) throw IOException("$name er size jana jayni")

                s.out.writeUTF(name); s.out.writeLong(size)
                cr.openInputStream(uri)!!.use { ins ->
                    val buf = ByteArray(65536); var sent = 0L
                    while (sent < size) {
                        val n = ins.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt())
                        if (n < 0) throw EOFException()
                        s.out.write(buf, 0, n); sent += n
                        Hub.progress.value = if (size == 0L) 1f else sent.toFloat() / size
                        Hub.status.value = "Pathachhi (${i + 1}/${uris.size}): $name"
                    }
                }
            }
            s.out.flush()
            s.inp.readBoolean()
        }
    }

    // ---------------- SERVER ----------------

    fun serve(sock: Socket) {
        sock.soTimeout = 30_000
        val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 65536))
        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 65536))

        if (inp.readUTF() != MAGIC) return
        val cid = inp.readUTF(); val cname = inp.readUTF()
        val cn = ByteArray(16); inp.readFully(cn)

        val known = Hub.store.peers().find { it.id == cid }
        var secret = known?.let { unhex(it.secret) }
        var pending = false
        if (secret == null) {
            secret = Pairing.validSecret()
            pending = secret != null
        }
        if (secret == null) { out.writeUTF(""); out.flush(); return }

        val sn = nonce()
        out.writeUTF(Hub.store.myId); out.write(sn)
        out.write(mac(secret, cn, sn, "S".toByteArray())); out.flush()

        val cmac = ByteArray(32); inp.readFully(cmac)
        val ok = MessageDigest.isEqual(cmac, mac(secret, sn, cn, "C".toByteArray()))
        out.writeBoolean(ok); out.flush()
        if (!ok) return

        if (pending) {
            Hub.addPeer(Peer(cid, cname, hex(secret)))
            Pairing.clear()
            Hub.status.value = "Pair hoyeche: $cname"
        }

        val count = inp.readInt()
        if (count !in 0..10_000) return
        repeat(count) { i ->
            val name = inp.readUTF(); val size = inp.readLong()
            receiveOne(inp, name, size, i + 1, count, cname)
        }
        out.writeBoolean(true); out.flush()
        if (count > 0) Hub.status.value = "$cname theke $count ti file peyechi (Downloads/SendPair)"
        Hub.progress.value = -1f
    }

    private fun receiveOne(inp: DataInputStream, rawName: String, size: Long, idx: Int, total: Int, from: String) {
        val name = rawName.substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|]"), "_").ifBlank { "file" }
        val cr = Hub.ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/SendPair")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Save korte parlam na")
        try {
            cr.openOutputStream(uri)!!.use { os ->
                val buf = ByteArray(65536); var left = size
                while (left > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw EOFException()
                    os.write(buf, 0, n); left -= n
                    Hub.progress.value = if (size == 0L) 1f else (size - left).toFloat() / size
                    Hub.status.value = "$from theke nichhi ($idx/$total): $name"
                }
            }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0)
            cr.update(uri, cv, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null); throw e
        }
    }
}
