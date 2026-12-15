package com.example.sendpair

import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Signaling = shudhu "ami ekhane achi, connect hobo?" message adan-pradan (SDP offer/answer).
 * Ekta free public pub/sub (ntfy.sh) use kore. File ekhan diye JAY NA — file jay direct phone-to-phone (WebRTC).
 * Protita message pair-er shared secret diye AES-GCM encrypted, topic-er naam-o secret theke bana (guess kora jay na).
 * Nijer server chaile: BASE = "https://tomar-ntfy-server" (ntfy self-host kora jay).
 */
object Signal {
    var BASE = "https://ntfy.sh"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(100, TimeUnit.SECONDS) // ntfy ~45s por por keepalive pathay
        .build()
    private val handlers = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    private val jobs = HashMap<String, Job>()
    private val rnd = SecureRandom()

    private fun topic(secret: ByteArray) = "sp" + Net.hex(Net.mac(secret, "topic".toByteArray())).take(30)
    private fun key(secret: ByteArray) = SecretKeySpec(Net.mac(secret, "enc".toByteArray()), "AES")

    private fun seal(secret: ByteArray, json: String): String {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(json.toByteArray()) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(secret), GCMParameterSpec(128, iv))
        return Base64.encodeToString(iv + c.doFinal(bos.toByteArray()), Base64.NO_WRAP)
    }

    private fun open(secret: ByteArray, text: String): JSONObject? = try {
        val raw = Base64.decode(text, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(secret), GCMParameterSpec(128, raw, 0, 12))
        val plain = c.doFinal(raw, 12, raw.size - 12)
        JSONObject(GZIPInputStream(ByteArrayInputStream(plain)).readBytes().decodeToString())
    } catch (e: Exception) { null }

    suspend fun publish(secret: ByteArray, msg: JSONObject) = withContext(Dispatchers.IO) {
        msg.put("from", Hub.store.myId).put("ts", System.currentTimeMillis())
        val body = seal(secret, msg.toString())
        if (body.length > 4000) throw IOException("Signaling message onek boro")
        val req = Request.Builder().url("$BASE/${topic(secret)}")
            .post(body.toRequestBody("text/plain".toMediaType())).build()
        try {
            http.newCall(req).execute().use { if (!it.isSuccessful) throw IOException("Signaling server error ${it.code}") }
        } catch (e: IOException) {
            throw IOException("Internet/signaling-e connect hoyni: ${e.message}")
        }
    }

    /** Ei secret-er topic-e ashā message-gulo (decrypted) onMsg-e dey. Network gele nije reconnect kore. */
    @Synchronized
    fun watch(secret: ByteArray, since: String? = null, onMsg: (JSONObject) -> Unit) {
        val t = topic(secret)
        handlers[t] = onMsg
        if (jobs.containsKey(t)) return
        jobs[t] = Hub.scope.launch {
            var last: String? = since
            var call: Call? = null
            coroutineContext.job.invokeOnCompletion { call?.cancel() }
            while (isActive) {
                try {
                    val url = "$BASE/$t/json" + (last?.let { "?since=$it" } ?: "")
                    val c = http.newCall(Request.Builder().url(url).build())
                    call = c
                    c.execute().use { r ->
                        val src = r.body!!.source()
                        while (!src.exhausted()) {
                            val line = src.readUtf8Line() ?: break
                            val o = JSONObject(line)
                            if (o.optString("event") != "message") continue
                            last = o.getString("id")
                            val m = open(secret, o.optString("message")) ?: continue
                            if (m.optString("from") == Hub.store.myId) continue
                            if (System.currentTimeMillis() - m.optLong("ts") > 120_000) continue
                            handlers[t]?.invoke(m)
                        }
                    }
                } catch (e: Exception) { /* reconnect */ }
                delay(3000)
            }
        }
    }

    @Synchronized
    fun unwatch(secret: ByteArray) {
        val t = topic(secret)
        handlers.remove(t)
        jobs.remove(t)?.cancel()
    }
}

/** Service chalu thakle: shob paired peer-er topic-e shuni + pairing QR dekhale tar topic-e-o. */
object Remote {
    fun start() {
        val watched = HashMap<String, Peer>()
        Hub.scope.launch {
            Hub.peers.collect { list ->
                val ids = list.map { it.id }.toSet()
                watched.keys.filter { it !in ids }.toList().forEach { id ->
                    Signal.unwatch(Net.unhex(watched.remove(id)!!.secret))
                }
                list.filter { it.id !in watched }.forEach { p ->
                    watched[p.id] = p
                    Signal.watch(Net.unhex(p.secret)) { m -> Rtc.onSignal(p, m) }
                }
            }
        }
        var pending: ByteArray? = null
        Hub.scope.launch {
            Pairing.payload.collect { pl ->
                pending?.let { old ->
                    if (Hub.peers.value.none { it.secret == Net.hex(old) }) Signal.unwatch(old)
                }
                pending = null
                val sec = Pairing.secret
                if (pl != null && sec != null) {
                    pending = sec
                    // "5m": QR dekhanor aage-pore ashā pair request-o dhorte
                    Signal.watch(sec, "5m") { m ->
                        if (m.optString("type") == "pair" && Pairing.validSecret() != null) {
                            val from = m.optString("from"); val name = m.optString("name", "Device")
                            if (from.isNotEmpty()) {
                                Hub.addPeer(Peer(from, name, Net.hex(sec)))
                                Hub.status.value = "Pair hoyeche: $name (internet diye)"
                                Pairing.clear()
                            }
                        }
                    }
                }
            }
        }
    }
}
