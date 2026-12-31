package com.radiopizzo.tx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class LiveBroadcastService : Service() {

    companion object {
        const val ACTION_START = "com.radiopizzo.tx.ACTION_START"
        const val ACTION_STOP = "com.radiopizzo.tx.ACTION_STOP"
        const val ACTION_STATUS = "com.radiopizzo.tx.ACTION_STATUS"
        const val EXTRA_STATUS = "status"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_MOUNT = "mount"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_TLS = "tls"
        const val EXTRA_SOURCE_MODE = "source_mode"
        const val EXTRA_TRACK_URI = "track_uri"

        private const val CHANNEL_ID = "radio_pizzo_tx_channel"
        private const val NOTIF_ID = 101
    }

    private var streamer: IcecastStreamer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBroadcast()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val modeName = intent.getStringExtra(EXTRA_SOURCE_MODE) ?: AudioSourceMode.MIC.name
                val mode = runCatching { AudioSourceMode.valueOf(modeName) }.getOrDefault(AudioSourceMode.MIC)
                val cfg = StreamConfig(
                    host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
                    port = intent.getIntExtra(EXTRA_PORT, 8000),
                    mount = intent.getStringExtra(EXTRA_MOUNT).orEmpty(),
                    password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty(),
                    useTls = intent.getBooleanExtra(EXTRA_TLS, false),
                    sourceMode = mode,
                    trackUri = intent.getStringExtra(EXTRA_TRACK_URI)
                )
                startBroadcast(cfg)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startBroadcast(cfg: StreamConfig) {
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_text_live)))

        streamer?.stop()
        streamer = IcecastStreamer(this, cfg) { status ->
            updateNotification(status)
            sendBroadcast(Intent(ACTION_STATUS).apply {
                setPackage(packageName)
                putExtra(EXTRA_STATUS, status)
            })
        }.also { it.start() }
    }

    private fun stopBroadcast() {
        streamer?.stop()
        streamer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        streamer?.stop()
        streamer = null
        super.onDestroy()
    }
}
