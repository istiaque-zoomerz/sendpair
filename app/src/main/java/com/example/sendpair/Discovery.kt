package com.example.sendpair

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/** mDNS/NSD diye same network-e paired device khuje ber kore. Kono server lage na. */
class Discovery(ctx: Context) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val type = "_sendpair._tcp."
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null

    private fun idOf(serviceName: String) = serviceName.removePrefix("SP-").substringBefore(' ')

    fun start(port: Int) {
        val me = Hub.store.myId
        val info = NsdServiceInfo().apply {
            serviceName = "SP-$me"; serviceType = type; setPort(port)
        }
        reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Hub.status.value = "NSD register fail ($e)" }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg)

        disc = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { Hub.status.value = "Discovery fail ($e)" }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) {
                if (s.serviceName.startsWith("SP-") && idOf(s.serviceName) != me) enqueue(s)
            }
            override fun onServiceLost(s: NsdServiceInfo) {
                Hub.online.value = Hub.online.value - idOf(s.serviceName)
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, disc)
    }

    fun stop() {
        runCatching { reg?.let { nsd.unregisterService(it) } }
        runCatching { disc?.let { nsd.stopServiceDiscovery(it) } }
    }

    @Synchronized private fun enqueue(s: NsdServiceInfo) { queue.addLast(s); next() }

    // NSD ek shathe ekta-i resolve korte dey, tai queue
    @Synchronized private fun next() {
        if (resolving) return
        val s = queue.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) { done() }
            override fun onServiceResolved(i: NsdServiceInfo) {
                val host = i.host?.hostAddress
                if (host != null) Hub.online.value = Hub.online.value + (idOf(i.serviceName) to Addr(host, i.port))
                done()
            }
        })
    }

    @Synchronized private fun done() { resolving = false; next() }
}
