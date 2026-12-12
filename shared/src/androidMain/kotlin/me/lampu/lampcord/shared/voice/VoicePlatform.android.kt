package me.lampu.lampcord.shared.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.app.Activity
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import me.lampu.lampcord.shared.model.Channel
import me.lampu.lampcord.shared.notifications.IncomingCallNotifier
import me.lampu.lampcord.shared.state.VoiceStore
import me.lampu.lampcord.shared.utils.AndroidContextProvider

@Composable
actual fun rememberVoiceJoin(voiceStore: VoiceStore): (Channel, Boolean) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<Pair<Channel, Boolean>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = pending
        pending = null
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && request != null) {
            voiceStore.connectToVoice(request.first, request.second)
        } else voiceStore.error = "Microphone permission is required for voice calls. Enable it in Android app settings."
    }
    return { channel, ring ->
        val preferences = context.getSharedPreferences("voice_permissions", 0)
        val askBluetooth = Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED &&
            !preferences.getBoolean("bluetooth_asked", false)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED && !askBluetooth) {
            voiceStore.connectToVoice(channel, ring)
        } else {
            pending = channel to ring
            if (askBluetooth) preferences.edit().putBoolean("bluetooth_asked", true).apply()
            launcher.launch(buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (askBluetooth) add(Manifest.permission.BLUETOOTH_CONNECT)
            }.toTypedArray())
        }
    }
}

actual fun startVoiceSession() {
    val context = AndroidContextProvider.applicationContext
    check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
}

actual fun stopVoiceSession() {
    val context = AndroidContextProvider.applicationContext
    context.stopService(Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService"))
}

actual fun notifyIncomingCall(channelId: String?) =
    IncomingCallNotifier.notifyIncomingCall(channelId)

object VideoCaptureActions {
    const val CAMERA_START = "me.lampu.lampcord.video.CAMERA_START"
    const val CAMERA_STOP = "me.lampu.lampcord.video.CAMERA_STOP"
    const val SCREEN_START = "me.lampu.lampcord.video.SCREEN_START"
    const val SCREEN_STOP = "me.lampu.lampcord.video.SCREEN_STOP"
    const val EXTRA_RESULT_CODE = "me.lampu.lampcord.video.RESULT_CODE"
    const val EXTRA_RESULT_DATA = "me.lampu.lampcord.video.RESULT_DATA"
}

@Composable
actual fun rememberVoiceCaptureActions(voiceStore: VoiceStore): VoiceCaptureActions {
    val context = LocalContext.current
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && voiceStore.isVoiceConnected) {
            voiceStore.setCameraTransmissionEnabled(true)
            val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
                .setAction(VideoCaptureActions.CAMERA_START)
            ContextCompat.startForegroundService(context, intent)
        } else if (!granted) {
            voiceStore.error = "Camera permission is required to send video."
        }
    }
    val projectionManager = remember { context.getSystemService(MediaProjectionManager::class.java) }
    val screenPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && voiceStore.isVoiceConnected) {
            voiceStore.startScreenShare()
            val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
                .setAction(VideoCaptureActions.SCREEN_START)
                .putExtra(VideoCaptureActions.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(VideoCaptureActions.EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        } else if (voiceStore.screenShareEnabled) {
            voiceStore.stopScreenShare()
        }
    }

    val toggleCamera: () -> Unit = {
        if (!voiceStore.isVoiceConnected) {
            voiceStore.error = "Join a voice call before enabling your camera."
        } else if (voiceStore.cameraEnabled) {
            voiceStore.setCameraTransmissionEnabled(false)
            val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
                .setAction(VideoCaptureActions.CAMERA_STOP)
            context.startService(intent)
        } else if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            voiceStore.setCameraTransmissionEnabled(true)
            val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
                .setAction(VideoCaptureActions.CAMERA_START)
            ContextCompat.startForegroundService(context, intent)
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    val toggleScreen: () -> Unit = {
        if (voiceStore.screenShareEnabled) {
            voiceStore.stopScreenShare()
            val intent = Intent().setClassName(context.packageName, "me.lampu.lampcord.VoiceCallService")
                .setAction(VideoCaptureActions.SCREEN_STOP)
            context.startService(intent)
        } else if (!voiceStore.isVoiceConnected) {
            voiceStore.error = "Join a voice call before sharing your screen."
        } else {
            screenPermission.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    return VoiceCaptureActions(
        supported = true,
        cameraEnabled = voiceStore.cameraEnabled,
        screenShareEnabled = voiceStore.screenShareEnabled,
        onToggleCamera = toggleCamera,
        onToggleScreenShare = toggleScreen
    )
}
