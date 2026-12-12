package me.lampu.lampcord.shared.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.snapshotFlow
import me.lampu.lampcord.shared.gateway.VoicePhase
import me.lampu.lampcord.shared.model.Channel
import me.lampu.lampcord.shared.notifications.playNotificationSound
import me.lampu.lampcord.shared.settings.Settings
import me.lampu.lampcord.shared.state.VoiceStore

@Composable
actual fun rememberVoiceJoin(voiceStore: VoiceStore): (Channel, Boolean) -> Unit = voiceStore::connectToVoice

@Composable
actual fun rememberVoiceCaptureActions(voiceStore: VoiceStore): VoiceCaptureActions {
    val scope = rememberCoroutineScope()
    val engine = remember(voiceStore) { DesktopVideoCaptureEngines.acquire(voiceStore) }
    DisposableEffect(engine) {
        onDispose { DesktopVideoCaptureEngines.release(voiceStore, engine) }
    }

    val toggleCamera: () -> Unit = {
        if (!NativeDesktopCapture.available) {
            voiceStore.error = NativeDesktopCapture.loadError
        } else if (!voiceStore.isVoiceConnected) {
            voiceStore.error = "Join a voice call before enabling your camera."
        } else if (voiceStore.cameraEnabled) {
            engine.stopCamera()
        } else {
            voiceStore.setCameraTransmissionEnabled(true)
            scope.launch {
                runCatching { engine.startCamera() }.onFailure { error ->
                    voiceStore.setCameraTransmissionEnabled(false)
                    voiceStore.error = "Could not start the Linux camera: " + error.message.orEmpty()
                }
            }
        }
    }

    val toggleScreen: () -> Unit = {
        if (!NativeDesktopCapture.available) {
            voiceStore.error = NativeDesktopCapture.loadError
        } else if (voiceStore.screenShareEnabled) {
            engine.stopScreen()
        } else if (!voiceStore.isVoiceConnected) {
            voiceStore.error = "Join a voice call before sharing your screen."
        } else {
            voiceStore.startScreenShare()
            scope.launch {
                val phase = withTimeoutOrNull(45_000) {
                    voiceStore.publisherStatus.first {
                        it.phase == VoicePhase.SECURE || it.phase == VoicePhase.FAILED
                    }?.phase
                }
                if (phase == VoicePhase.SECURE) {
                    runCatching { engine.startScreen() }.onFailure { error ->
                        engine.stopScreen()
                        voiceStore.error = "Could not start Linux screen sharing: " + error.message.orEmpty()
                    }
                } else {
                    voiceStore.stopScreenShare()
                    voiceStore.error = if (phase == VoicePhase.FAILED) {
                        voiceStore.screenShareConnection.error ?: "Could not establish an encrypted Go Live session."
                    } else {
                        "Timed out while preparing the encrypted Go Live session."
                    }
                }
            }
        }
    }

    return VoiceCaptureActions(
        supported = NativeDesktopCapture.available,
        cameraEnabled = voiceStore.cameraEnabled,
        screenShareEnabled = voiceStore.screenShareEnabled,
        onToggleCamera = toggleCamera,
        onToggleScreenShare = toggleScreen
    )
}

actual fun startVoiceSession() = Unit
actual fun stopVoiceSession() = Unit
actual fun notifyIncomingCall(channelId: String?) {
    if (channelId != null && Settings.shared.incomingCallSound) {
        playNotificationSound()
    }
}
