package me.lampu.lampcord.shared.gateway

import androidx.compose.ui.graphics.ImageBitmap
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json

enum class VoicePhase { DISCONNECTED, CONNECTING, CONNECTED, SECURE, FAILED }

data class VoiceConnectionStatus(
    val channelId: String? = null,
    val phase: VoicePhase = VoicePhase.DISCONNECTED,
    val error: String? = null,
    val verificationCode: String = "",
    val speaking: Set<String> = emptySet()
)

expect class VoiceGatewayManager(client: HttpClient, json: Json) {
    val status: StateFlow<VoiceConnectionStatus>
    /** Latest decoded camera frame of each call participant who is sending video. */
    val videoFrames: StateFlow<Map<String, ImageBitmap>>
    /** Connection to the Go Live stream being watched; status uses the stream key. */
    val streamStatus: StateFlow<VoiceConnectionStatus>
    val streamFrame: StateFlow<ImageBitmap?>
    val publisherStatus: StateFlow<VoiceConnectionStatus>
    /** `true` requests a keyframe from the Go Live encoder; `false` requests one from the camera encoder. */
    val videoKeyframeRequests: SharedFlow<Boolean>
    fun connect(endpoint: String, serverId: String, channelId: String, userId: String, sessionId: String, token: String)
    fun watchStream(endpoint: String, rtcServerId: String, rtcChannelId: String, streamKey: String, userId: String, sessionId: String, token: String)
    fun stopStream()
    fun startScreenShare(endpoint: String, rtcServerId: String, rtcChannelId: String, streamKey: String, userId: String, sessionId: String, token: String)
    fun stopScreenShare()
    fun sendScreenFrame(frame: ByteArray, timestamp90k: Int): Boolean
    /** PCM audio captured from an application being shared on Go Live. */
    fun sendScreenAudio(pcm: ShortArray): Boolean
    fun setMuted(muted: Boolean, deafened: Boolean)
    fun setCameraEnabled(enabled: Boolean)
    fun sendCameraFrame(frame: ByteArray, timestamp90k: Int): Boolean
    fun setSpeaker(enabled: Boolean)
    fun disconnect()
    fun close()
}
