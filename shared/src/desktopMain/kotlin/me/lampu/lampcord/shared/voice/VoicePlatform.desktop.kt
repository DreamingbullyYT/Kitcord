package me.lampu.lampcord.shared.voice

import androidx.compose.runtime.Composable
import me.lampu.lampcord.shared.model.Channel
import me.lampu.lampcord.shared.notifications.playNotificationSound
import me.lampu.lampcord.shared.settings.Settings
import me.lampu.lampcord.shared.state.VoiceStore

@Composable
actual fun rememberVoiceJoin(voiceStore: VoiceStore): (Channel, Boolean) -> Unit = voiceStore::connectToVoice
@Composable
actual fun rememberVoiceCaptureActions(voiceStore: VoiceStore): VoiceCaptureActions =
    VoiceCaptureActions(
        supported = false,
        cameraEnabled = false,
        screenShareEnabled = false,
        onToggleCamera = { voiceStore.error = "Linux capture backend is not available in this build yet." },
        onToggleScreenShare = { voiceStore.error = "Linux screen sharing is not available in this build yet." }
    )

actual fun startVoiceSession() = Unit
actual fun stopVoiceSession() = Unit
actual fun notifyIncomingCall(channelId: String?) {
    if (channelId != null && Settings.shared.incomingCallSound) {
        playNotificationSound()
    }
}
