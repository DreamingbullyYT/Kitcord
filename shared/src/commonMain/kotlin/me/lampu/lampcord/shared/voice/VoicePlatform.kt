package me.lampu.lampcord.shared.voice

import androidx.compose.runtime.Composable
import me.lampu.lampcord.shared.model.Channel
import me.lampu.lampcord.shared.state.VoiceStore

data class VoiceCaptureActions(
    val supported: Boolean,
    val cameraEnabled: Boolean,
    val screenShareEnabled: Boolean,
    val onToggleCamera: () -> Unit,
    val onToggleScreenShare: () -> Unit
)

@Composable
expect fun rememberVoiceJoin(voiceStore: VoiceStore): (Channel, Boolean) -> Unit

@Composable
expect fun rememberVoiceCaptureActions(voiceStore: VoiceStore): VoiceCaptureActions

expect fun startVoiceSession()
expect fun stopVoiceSession()
expect fun notifyIncomingCall(channelId: String?)
