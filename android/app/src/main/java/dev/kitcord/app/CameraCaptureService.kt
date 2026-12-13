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
 * Camera foreground service used only after an explicit camera-on action while the app is visible.
 * CAMERA must already be granted; Android enforces while-in-use and foreground-service rules.
 */
class CameraCaptureService : Service() {
    private var controller: AndroidCameraController? = null
    private var mediaHandle: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCamera()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (controller != null) return START_NOT_STICKY

        val handle = intent?.getLongExtra(EXTRA_MEDIA_HANDLE, 0L) ?: 0L
        val front = intent?.getBooleanExtra(EXTRA_FRONT_CAMERA, true) ?: true
        mediaHandle = handle
        if (handle <= 0L ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        runCatching {
            AndroidCameraController(applicationContext, handle, front) {
                stopCamera()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }.also { camera ->
                controller = camera
                camera.start()
            }
        }.onFailure {
            stopCamera()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    private fun stopCamera() {
        controller?.close()
        controller = null
        if (mediaHandle > 0L) {
            NativeCore.nativeSetCameraGeneration(mediaHandle, 0L)
        }
        mediaHandle = 0L
    }

    override fun onDestroy() {
        stopCamera()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Kitcord camera", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, CameraCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Kitcord camera active")
            .setContentText("Camera is being shared")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()
    }

    companion object {
        private const val ACTION_STOP = "dev.kitcord.app.action.STOP_CAMERA"
        private const val EXTRA_MEDIA_HANDLE = "dev.kitcord.app.extra.MEDIA_HANDLE"
        private const val EXTRA_FRONT_CAMERA = "dev.kitcord.app.extra.FRONT_CAMERA"
        private const val CHANNEL_ID = "kitcord-camera"
        private const val NOTIFICATION_ID = 4103

        fun start(context: Context, mediaHandle: Long, preferFrontCamera: Boolean) {
            require(mediaHandle > 0L)
            val intent = Intent(context, CameraCaptureService::class.java)
                .putExtra(EXTRA_MEDIA_HANDLE, mediaHandle)
                .putExtra(EXTRA_FRONT_CAMERA, preferFrontCamera)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, CameraCaptureService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
