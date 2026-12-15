package com.example.sendpair

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.net.ServerSocket

/** Background-e socket server chalay + NSD-te nijeke advertise kore, jate onno phone file pathate pare. */
class ShareService : Service() {
    private var job: Job? = null
    private var server: ServerSocket? = null
    private var discovery: Discovery? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sp", "SendPair", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = NotificationCompat.Builder(this, "sp")
            .setContentTitle("SendPair chalu ache")
            .setContentText("Paired device theke file nite prostut")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        Remote.start()
        job = Hub.scope.launch {
            val ss = ServerSocket(0)
            server = ss
            discovery = Discovery(this@ShareService).also { it.start(ss.localPort) }
            while (true) {
                val s = ss.accept()
                launch {
                    try { Net.serve(s) }
                    catch (e: Exception) { Hub.status.value = "Receive error: ${e.message}"; Hub.progress.value = -1f }
                    finally { runCatching { s.close() } }
                }
            }
        }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onDestroy() {
        discovery?.stop(); runCatching { server?.close() }; job?.cancel()
        super.onDestroy()
    }
}
