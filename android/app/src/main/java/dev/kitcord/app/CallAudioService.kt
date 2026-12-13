package dev.kitcord.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps an explicitly started call microphone alive while the Activity is backgrounded.
 * RECORD_AUDIO must already be granted before the caller starts this foreground service.
 */
class CallAudioService : Service() {
    private var engine: AndroidAudioEngine? = null
    private var mediaHandle: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEngine()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (engine != null) {
            return START_NOT_STICKY
        }

        val handle = intent?.getLongExtra(EXTRA_MEDIA_HANDLE, 0L) ?: 0L
        if (handle <= 0L ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        mediaHandle = handle
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        runCatching {
            AndroidAudioEngine(applicationContext, handle).also { it.start() }
        }.onSuccess {
            engine = it
        }.onFailure {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopEngine()
        super.onDestroy()
    }

    private fun stopEngine() {
        engine?.close()
        engine = null
        if (mediaHandle > 0L) {
            NativeCore.nativeStopVoice(mediaHandle)
            mediaHandle = 0L
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Kitcord call audio", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CallAudioService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Kitcord call active")
            .setContentText("Microphone is active")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()
    }

    companion object {
        private const val ACTION_STOP = "dev.kitcord.app.action.STOP_CALL_AUDIO"
        private const val EXTRA_MEDIA_HANDLE = "dev.kitcord.app.extra.MEDIA_HANDLE"
        private const val CHANNEL_ID = "kitcord-call-audio"
        private const val NOTIFICATION_ID = 4101

        fun start(context: Context, mediaHandle: Long) {
            require(mediaHandle > 0L)
            val intent = Intent(context, CallAudioService::class.java)
                .putExtra(EXTRA_MEDIA_HANDLE, mediaHandle)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, CallAudioService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
