
package com.replayclip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

class ControlMonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "control_monitor"
        private const val NOTIFICATION_ID = 20
        private const val POLL_INTERVAL_MS = 5_000L
    }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var polling = false

    private val poll = object : Runnable {
        override fun run() {
            if (!polling) return

            SupabaseControl.getStatus { status ->

                if (!status.equals("active", ignoreCase = true)
                    && RecorderService.running
                ) {
                    val stopIntent = Intent(
                        this@ControlMonitorService,
                        RecorderService::class.java
                    ).setAction(RecorderService.ACTION_STOP)

                    startService(stopIntent)
                }

                if (polling) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        createChannel()
        startMonitorForeground()

        polling = true
        handler.post(poll)
    }

    private fun startMonitorForeground() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacks(poll)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Monitoramento do ReplayClip",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Cold Clipador")
            .setContentText("Verificando autorização do servidor…")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }
}
