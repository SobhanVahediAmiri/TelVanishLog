package com.example.typingalert

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.app.PendingIntent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class TypingDetectorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForeground(ONGOING_NOTIFICATION_ID, buildOngoingNotification())
        TelegramClientManager.initialize(applicationContext, serviceScope)
        serviceScope.launch {
            TelegramClientManager.monitoring.collect {
                getSystemService(NotificationManager::class.java)
                    .notify(ONGOING_NOTIFICATION_ID, buildOngoingNotification())
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        TelegramClientManager.stopDetection()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    ONGOING_CHANNEL_ID,
                    "TelVanishLog status",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Ongoing status for TelVanishLog"
                    setShowBadge(false)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Typing alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Alerts when a private chat typing session ends without a message" }
            )
        }
    }

    private fun buildOngoingNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, ONGOING_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("TelVanishLog Active")
            .setContentText(
                if (TelegramClientManager.monitoring.value) "Monitoring private Telegram chats"
                else "Monitoring paused"
            )
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp)
            .build()
    }

    companion object {
        private const val ONGOING_CHANNEL_ID = "typing_detector_status"
        private const val ONGOING_NOTIFICATION_ID = 100
        private const val ALERT_CHANNEL_ID = "typing_alerts"
    }
}
