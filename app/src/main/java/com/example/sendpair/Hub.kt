package com.example.sendpair

import android.content.Context
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

data class Addr(val host: String, val port: Int)
data class Peer(val id: String, val name: String, val secret: String)

/** Paired device-gulo encrypted storage-e thake (Android Keystore-backed). */
class Store(c: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        c, "sendpair",
        MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    val myId: String
        get() = prefs.getString("myId", null)
            ?: UUID.randomUUID().toString().replace("-", "").take(8)
                .also { prefs.edit().putString("myId", it).apply() }

    val myName: String get() = Build.MODEL ?: "Android"

    fun peers(): List<Peer> {
        val a = JSONArray(prefs.getString("peers", "[]"))
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Peer(o.getString("id"), o.getString("name"), o.getString("secret"))
        }
    }

    fun save(list: List<Peer>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("secret", it.secret)) }
        prefs.edit().putString("peers", a.toString()).apply()
    }
}

object Hub {
    lateinit var ctx: Context
    lateinit var store: Store
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val online = MutableStateFlow<Map<String, Addr>>(emptyMap())
    val peers = MutableStateFlow<List<Peer>>(emptyList())
    val status = MutableStateFlow("Ready")
    val progress = MutableStateFlow(-1f)

    fun init(c: Context) {
        ctx = c.applicationContext
        store = Store(ctx)
        peers.value = store.peers()
    }

    @Synchronized
    fun addPeer(p: Peer) {
        store.save(store.peers().filter { it.id != p.id } + p)
        peers.value = store.peers()
    }

    @Synchronized
    fun removePeer(id: String) {
        store.save(store.peers().filter { it.id != id })
        peers.value = store.peers()
    }
}

/** Pairing-er shomoy QR-e dekhano ek-bar-er secret. */
object Pairing {
    @Volatile var secret: ByteArray? = null
    @Volatile private var until = 0L
    val payload = MutableStateFlow<String?>(null)

    fun start() {
        val s = ByteArray(16).also { SecureRandom().nextBytes(it) }
        secret = s
        until = System.currentTimeMillis() + 5 * 60_000
        payload.value = JSONObject()
            .put("id", Hub.store.myId)
            .put("name", Hub.store.myName)
            .put("secret", Net.hex(s))
            .toString()
    }

    fun validSecret(): ByteArray? = if (System.currentTimeMillis() < until) secret else null

    fun clear() {
        secret = null
        payload.value = null
    }
}
