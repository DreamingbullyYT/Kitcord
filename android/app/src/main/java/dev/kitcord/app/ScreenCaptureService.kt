package dev.kitcord.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder

/**
 * User-consented screen capture. Each instance obtains one MediaProjection token and creates
 * exactly one VirtualDisplay, matching Android 14+ projection lifetime requirements.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaHandle: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = getResultData(intent)
        mediaHandle = intent?.getLongExtra(EXTRA_MEDIA_HANDLE, 0L) ?: 0L
        val width = intent?.getIntExtra(EXTRA_WIDTH, 0) ?: 0
        val height = intent?.getIntExtra(EXTRA_HEIGHT, 0) ?: 0
        val densityDpi = intent?.getIntExtra(EXTRA_DENSITY_DPI, 0) ?: 0
        if (resultCode == 0 || resultData == null || mediaHandle <= 0L ||
            width <= 0 || height <= 0 || densityDpi <= 0
        ) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val activeProjection = runCatching {
            manager.getMediaProjection(resultCode, resultData)
        }.getOrNull()
        if (activeProjection == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        projection = activeProjection

        captureThread = HandlerThread("kitcord-screen-capture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture(stopProjection = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        projectionCallback = callback
        activeProjection.registerCallback(callback, captureHandler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ source ->
            source.acquireLatestImage()?.use { image ->
                submitFrame(image)
            }
        }, captureHandler)

        virtualDisplay = runCatching {
            activeProjection.createVirtualDisplay(
                "Kitcord screen share",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler,
            )
        }.getOrNull()

        if (virtualDisplay == null) {
            stopCapture(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun submitFrame(image: Image) {
        if (image.planes.isEmpty()) return
        val plane = image.planes[0]
        if (plane.pixelStride != 4) return

        val requiredBytes = runCatching {
            Math.multiplyExact(plane.rowStride, image.height)
        }.getOrNull() ?: return
        if (requiredBytes <= 0 || requiredBytes > 33_177_600) return

        val source = plane.buffer.duplicate()
        if (source.capacity() < requiredBytes) return
        source.position(0)
        source.limit(requiredBytes)
        val pixels = ByteArray(requiredBytes)
        source.get(pixels)

        val status = NativeCore.nativePushScreenRgba(
            mediaHandle,
            image.width,
            image.height,
            plane.rowStride,
            pixels,
        )
        if (status < 0) {
            stopCapture(stopProjection = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Status 1 means the one-frame native queue is full; this frame is intentionally dropped.
    }

    private fun stopCapture(stopProjection: Boolean) {
        if (mediaHandle > 0L) {
            NativeCore.nativeStopScreenStream(mediaHandle)
        }
        imageReader?.setOnImageAvailableListener(null, null)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null

        val activeProjection = projection
        val callback = projectionCallback
        if (activeProjection != null && callback != null) {
            runCatching { activeProjection.unregisterCallback(callback) }
        }
        projectionCallback = null
        projection = null
        if (stopProjection) {
            runCatching { activeProjection?.stop() }
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        mediaHandle = 0L
    }

    override fun onDestroy() {
        stopCapture(stopProjection = true)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Kitcord screen sharing", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Kitcord screen sharing")
            .setContentText("Your screen is being shared")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()
    }

    private fun getResultData(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    companion object {
        private const val ACTION_STOP = "dev.kitcord.app.action.STOP_SCREEN_CAPTURE"
        private const val EXTRA_RESULT_CODE = "dev.kitcord.app.extra.RESULT_CODE"
        private const val EXTRA_RESULT_DATA = "dev.kitcord.app.extra.RESULT_DATA"
        private const val EXTRA_MEDIA_HANDLE = "dev.kitcord.app.extra.MEDIA_HANDLE"
        private const val EXTRA_WIDTH = "dev.kitcord.app.extra.WIDTH"
        private const val EXTRA_HEIGHT = "dev.kitcord.app.extra.HEIGHT"
        private const val EXTRA_DENSITY_DPI = "dev.kitcord.app.extra.DENSITY_DPI"
        private const val CHANNEL_ID = "kitcord-screen-capture"
        private const val NOTIFICATION_ID = 4102

        fun start(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            mediaHandle: Long,
            width: Int,
            height: Int,
            densityDpi: Int,
        ) {
            require(mediaHandle > 0L)
            val intent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
                .putExtra(EXTRA_MEDIA_HANDLE, mediaHandle)
                .putExtra(EXTRA_WIDTH, width)
                .putExtra(EXTRA_HEIGHT, height)
                .putExtra(EXTRA_DENSITY_DPI, densityDpi)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
