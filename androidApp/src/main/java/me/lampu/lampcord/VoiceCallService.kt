package me.lampu.lampcord

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import androidx.compose.runtime.snapshotFlow
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import me.lampu.lampcord.shared.gateway.VoicePhase
import me.lampu.lampcord.shared.notifications.NotificationIds
import me.lampu.lampcord.shared.state.VoiceStore
import me.lampu.lampcord.shared.voice.VideoCaptureActions
import org.koin.android.ext.android.getKoin

class VoiceCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val store get() = getKoin().get<VoiceStore>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var videoCapture: AndroidVideoCaptureEngine? = null
    @Volatile private var cameraCaptureRequested = false
    @Volatile private var screenCaptureRequested = false

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_voice_calls), NotificationManager.IMPORTANCE_LOW)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NotificationIds.VOICE_SESSION,
                notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NotificationIds.VOICE_SESSION, notification())
        }
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Lampcord:VoiceCall").also { it.acquire() }
        @Suppress("DEPRECATION")
        val wifiMode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = getSystemService(WifiManager::class.java)
            ?.createWifiLock(wifiMode, "Lampcord:VoiceWifi")
            ?.also { it.setReferenceCounted(false); it.acquire() }
        scope.launch {
            snapshotFlow { Triple(store.activeChannel?.id, store.connection.phase, store.selfMuted) }.collect {
                manager.notify(NotificationIds.VOICE_SESSION, notification())
            }
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun action(name: String) = PendingIntent.getService(this, name.hashCode(), Intent(this, VoiceCallService::class.java).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val description = when (store.connection.phase) {
            VoicePhase.SECURE -> getString(R.string.notification_voice_encrypted)
            VoicePhase.CONNECTED -> getString(R.string.notification_voice_waiting)
            else -> getString(R.string.notification_voice_connecting)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setColor(getColor(R.color.notification_accent))
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(store.activeChannel?.name ?: getString(R.string.notification_voice_title))
            .setContentText(description)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, getString(if (store.selfMuted) R.string.notification_voice_unmute else R.string.notification_voice_mute), action(ACTION_MUTE))
            .addAction(0, getString(R.string.notification_voice_end), action(ACTION_END))
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> store.toggleVoiceMute()
            ACTION_END -> { store.disconnectFromVoice(); stopSelf() }
            VideoCaptureActions.CAMERA_START -> startCameraCapture()
            VideoCaptureActions.CAMERA_STOP -> stopCameraCapture()
            VideoCaptureActions.SCREEN_START -> startScreenCapture(intent)
            VideoCaptureActions.SCREEN_STOP -> stopScreenCapture()
        }
        if (store.activeChannel == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun captureEngine() = videoCapture ?: AndroidVideoCaptureEngine(
        this,
        store,
        onError = { message ->
            scope.launch {
                store.error = message
                if (cameraCaptureRequested) {
                    videoCapture?.stopCamera()
                    store.setCameraTransmissionEnabled(false)
                }
                if (screenCaptureRequested) {
                    videoCapture?.stopScreenShare()
                    store.stopScreenShare()
                }
                cameraCaptureRequested = false
                screenCaptureRequested = false
                updateForegroundTypes()
            }
        },
        onScreenStopped = {
            scope.launch {
                if (store.screenShareEnabled) store.stopScreenShare()
                screenCaptureRequested = false
                updateForegroundTypes()
            }
        }
    ).also { videoCapture = it }

    private fun startCameraCapture() {
        cameraCaptureRequested = true
        updateForegroundTypes()
        try {
            captureEngine().startCamera()
        } catch (error: Throwable) {
            cameraCaptureRequested = false
            store.setCameraTransmissionEnabled(false)
            store.error = "Could not start the camera: " + error.message.orEmpty()
            updateForegroundTypes()
        }
    }

    private fun stopCameraCapture() {
        cameraCaptureRequested = false
        videoCapture?.stopCamera()
        store.setCameraTransmissionEnabled(false)
        updateForegroundTypes()
    }

    private fun startScreenCapture(intent: Intent) {
        val resultCode = intent.getIntExtra(VideoCaptureActions.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(VideoCaptureActions.EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(VideoCaptureActions.EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            store.error = "Android did not return screen-capture permission."
            store.stopScreenShare()
            return
        }
        screenCaptureRequested = true
        updateForegroundTypes()
        try {
            captureEngine().startScreenShare(resultCode, data)
        } catch (error: Throwable) {
            screenCaptureRequested = false
            store.stopScreenShare()
            store.error = "Could not start screen sharing: " + error.message.orEmpty()
            updateForegroundTypes()
        }
    }

    private fun stopScreenCapture() {
        screenCaptureRequested = false
        videoCapture?.stopScreenShare()
        store.stopScreenShare()
        updateForegroundTypes()
    }

    private fun updateForegroundTypes() {
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT >= 30 && cameraCaptureRequested) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (screenCaptureRequested) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NotificationIds.VOICE_SESSION, notification(), types)
        } else {
            startForeground(NotificationIds.VOICE_SESSION, notification())
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        store.disconnectFromVoice()
        stopSelf()
    }

    override fun onDestroy() {
        videoCapture?.stopAll()
        videoCapture = null
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val CHANNEL_ID = "lampcord_voice_calls"
        const val ACTION_MUTE = "me.lampu.lampcord.voice.MUTE"
        const val ACTION_END = "me.lampu.lampcord.voice.END"
    }
}
