package com.akira.mandotv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Mantiene vivo el servidor del vídeo mientras la tele lo reproduce, aunque el móvil esté bloqueado. */
class CastService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val ip = getSharedPreferences("mando", MODE_PRIVATE).getString("ip", "") ?: ""
            Thread {
                try { if (ip.isNotEmpty()) Dlna.stop(ip) } catch (_: Exception) {}
            }.start()
            MediaServer.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra("title") ?: "Vídeo"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, "Envío a la tele", NotificationManager.IMPORTANCE_LOW))
            }
        }
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        @Suppress("DEPRECATION")
        val n = b.setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Enviando a la tele")
            .setContentText(title)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Detener", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(ID, n)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        MediaServer.stop()
        super.onDestroy()
    }

    companion object {
        const val CH = "envio"
        const val ID = 42
        const val ACTION_STOP = "com.akira.mandotv.STOP_CAST"
    }
}
