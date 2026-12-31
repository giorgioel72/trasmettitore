package com.radiopizzo.tx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class BroadcastService : Service() {

    companion object {
        const val CHANNEL_ID = "radio_pizzo_tx_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.radiopizzo.tx.action.START"
        const val ACTION_STOP = "com.radiopizzo.tx.action.STOP"
        const val ACTION_TALKOVER = "com.radiopizzo.tx.action.TALKOVER"
        const val EXTRA_TALKOVER_ENABLED = "extra_talkover_enabled"

        @Volatile
        var currentStatus: String = "Pronto"
            private set

        @Volatile
        var currentTrackIndex: Int = -1
            private set

        @Volatile
        var isStreaming: Boolean = false
            private set

        @Volatile
        var isTalkoverActive: Boolean = false
            private set

        var statusListener: ((String, Int, Boolean, Boolean) -> Unit)? = null

        fun startStream(context: Context, config: StreamConfig) {
            StreamConfigStore.save(context, config)
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopStream(context: Context) {
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setTalkover(context: Context, enabled: Boolean) {
            isTalkoverActive = enabled
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_TALKOVER
                putExtra(EXTRA_TALKOVER_ENABLED, enabled)
            }
            context.startService(intent)
        }
    }

    private var streamer: IcecastStreamer? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val config = StreamConfigStore.load(this)
                startForeground(NOTIFICATION_ID, buildNotification("Connessione a ${config.host}:${config.port}..."))
                streamer?.stop()
                isStreaming = true
                streamer = IcecastStreamer(this, config) { status, trackIdx ->
                    currentStatus = status
                    currentTrackIndex = trackIdx
                    val activeNow = status.startsWith("In onda")
                    isStreaming = activeNow
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(status))
                    statusListener?.invoke(status, trackIdx, activeNow, isTalkoverActive)
                }.apply {
                    setTalkoverEnabled(isTalkoverActive)
                    start()
                }
            }

            ACTION_TALKOVER -> {
                val enabled = intent.getBooleanExtra(EXTRA_TALKOVER_ENABLED, false)
                isTalkoverActive = enabled
                streamer?.setTalkoverEnabled(enabled)
                statusListener?.invoke(currentStatus, currentTrackIndex, isStreaming, isTalkoverActive)
            }

            ACTION_STOP -> {
                isTalkoverActive = false
                streamer?.stop()
                streamer = null
                isStreaming = false
                currentTrackIndex = -1
                currentStatus = "Disconnesso"
                statusListener?.invoke(currentStatus, -1, false, false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        streamer?.stop()
        streamer = null
        isStreaming = false
        isTalkoverActive = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Radio Pizzo TX",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Radio Pizzo TX")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
