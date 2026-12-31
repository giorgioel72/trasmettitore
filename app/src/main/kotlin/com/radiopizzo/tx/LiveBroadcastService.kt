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
        const val ACTION_TALKOVER = "com.radiopizzo.tx.ACTION_TALKOVER"
        const val ACTION_STATUS = "com.radiopizzo.tx.ACTION_STATUS"
        const val EXTRA_STATUS = "status"
        const val EXTRA_ACTIVE_INDEX = "active_index"

        const val EXTRA_MOUNT = "mount"
        const val EXTRA_SOURCE_MODE = "source_mode"
        const val EXTRA_TALKOVER_ENABLED = "talkover_enabled"

        private const val CHANNEL_ID = "radio_pizzo_tx_channel"
        private const val NOTIF_ID = 101
    }

    private var streamer: IcecastStreamer? = null
    private var pendingTalkoverEnabled: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                pendingTalkoverEnabled = false
                stopBroadcast()
                return START_NOT_STICKY
            }
            ACTION_TALKOVER -> {
                val enabled = intent.getBooleanExtra(EXTRA_TALKOVER_ENABLED, false)
                pendingTalkoverEnabled = enabled
                streamer?.setTalkoverEnabled(enabled)
                return START_STICKY
            }
            ACTION_START -> {
                val prefs = getSharedPreferences("tx_prefs", Context.MODE_PRIVATE)
                val modeName = intent.getStringExtra(EXTRA_SOURCE_MODE) ?: AudioSourceMode.MIC.name
                val mode = runCatching { AudioSourceMode.valueOf(modeName) }.getOrDefault(AudioSourceMode.MIC)
                val mountOverride = intent.getStringExtra(EXTRA_MOUNT)
                val mount = if (!mountOverride.isNullOrBlank()) mountOverride else (prefs.getString("mount", "/live") ?: "/live")
                pendingTalkoverEnabled = intent.getBooleanExtra(EXTRA_TALKOVER_ENABLED, false)

                val cfg = StreamConfig(
                    host = prefs.getString("host", "") ?: "",
                    port = prefs.getInt("port", 8000),
                    mount = mount,
                    password = prefs.getString("password", "") ?: "",
                    useTls = prefs.getBoolean("tls", false),
                    sourceMode = mode,
                    playlist = PlaylistStore.load(this),
                    loopPlaylist = prefs.getBoolean("loop_playlist", false)
                )
                startBroadcast(cfg, pendingTalkoverEnabled)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startBroadcast(cfg: StreamConfig, talkoverEnabled: Boolean) {
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_text_live)))

        streamer?.stop()
        streamer = IcecastStreamer(this, cfg) { status, activeIndex ->
            updateNotification(status)
            sendBroadcast(Intent(ACTION_STATUS).apply {
                setPackage(packageName)
                putExtra(EXTRA_STATUS, status)
                putExtra(EXTRA_ACTIVE_INDEX, activeIndex)
            })
        }.also {
            it.setTalkoverEnabled(talkoverEnabled)
            it.start()
        }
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
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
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
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        streamer?.stop()
        streamer = null
        super.onDestroy()
    }
}
