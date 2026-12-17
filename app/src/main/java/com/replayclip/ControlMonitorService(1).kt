package com.replayclip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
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
    @Volatile private var polling = false

    private val poll = object : Runnable {
        override fun run() {
            if (!polling) return
            // A próxima consulta só é agendada depois da resposta da anterior.
            SupabaseControl.getStatus { status ->
                // Qualquer estado diferente de "active" (inclusive erro/null)
                // bloqueia a captura que já estiver em andamento.
                if (status != "active" && RecorderService.running) {
                    val stopIntent = Intent(this@ControlMonitorService, RecorderService::class.java)
                        .setAction(RecorderService.ACTION_STOP)
                    startService(stopIntent)
                }
                if (polling) handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        polling = true
        handler.post(poll)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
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
            .setContentText("Verificando autorização do aplicativo…")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }
}
