package dev.kitcord.app

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

/** Ephemeral credentials returned by Discord after joining the corresponding voice gateway. */
data class AndroidVoiceServerCredentials(
    val channel: Long,
    val guild: Long,
    val user: Long,
    val peer: Long,
    val session: String,
    val token: String,
    val endpoint: String,
)

/**
 * Owns one native media handle for the lifetime of a call/media session.
 * The handle is closed only after the associated Android capture services have stopped.
 */
class AndroidMediaSession : AutoCloseable {
    val handle: Long = NativeCore.nativeOpenMediaSession()
    private val closed = AtomicBoolean(false)

    init {
        check(handle > 0L) { "Native media session could not be opened" }
    }

    fun startAudio(context: Context) {
        check(!closed.get()) { "Media session is closed" }
        CallAudioService.start(context, handle)
    }

    /**
     * Starts the Rust voice transport with short-lived voice-server credentials.
     * These are not Discord account login credentials.
     */
    fun startVoice(
        channel: Long,
        guild: Long,
        user: Long,
        peer: Long,
        session: String,
        token: String,
        endpoint: String,
    ): Int {
        check(!closed.get()) { "Media session is closed" }
        return NativeCore.nativeStartVoice(
            handle, channel, guild, user, peer, session, token, endpoint,
        )
    }

    fun voiceStatus(): Int = NativeCore.nativeVoiceStatus(handle)

    fun stopVoice() {
        NativeCore.nativeStopVoice(handle)
    }

    fun stopAudio(context: Context) {
        CallAudioService.stop(context)
    }

    fun startCamera(context: Context, preferFrontCamera: Boolean = true) {
        check(!closed.get()) { "Media session is closed" }
        val generation = System.nanoTime().coerceAtLeast(1L)
        check(NativeCore.nativeSetCameraGeneration(handle, generation) == 0) {
            "Native camera generation could not be activated"
        }
        try {
            CameraCaptureService.start(context, handle, preferFrontCamera)
        } catch (error: Throwable) {
            NativeCore.nativeSetCameraGeneration(handle, 0L)
            throw error
        }
    }

    fun stopCamera(context: Context) {
        NativeCore.nativeSetCameraGeneration(handle, 0L)
        CameraCaptureService.stop(context)
    }

    fun startScreenCapture(
        requester: ScreenCaptureRequester,
    ) {
        check(!closed.get()) { "Media session is closed" }
        requester.request(handle)
    }

    /**
     * Starts the separate Go Live gateway using the active call's shared DAVE identity.
     * Android's consent prompt is shown next; only after approval is MediaProjection started.
     */
    fun startScreenShare(
        requester: ScreenCaptureRequester,
        credentials: AndroidVoiceServerCredentials,
        fps: Int = 30,
    ) {
        check(!closed.get()) { "Media session is closed" }
        requester.request(handle, fps) { width, height ->
            NativeCore.nativeStartScreenStream(
                handle,
                credentials.channel,
                credentials.guild,
                credentials.user,
                credentials.peer,
                credentials.session,
                credentials.token,
                credentials.endpoint,
                width,
                height,
                fps,
            ) == 0
        }
    }

    fun screenStreamStatus(): Int = NativeCore.nativeScreenStreamStatus(handle)

    fun stopScreenCapture(context: Context) {
        NativeCore.nativeStopScreenStream(handle)
        ScreenCaptureService.stop(context)
    }

    fun stop(context: Context) {
        if (!closed.get()) {
            stopVoice()
            CallAudioService.stop(context)
            CameraCaptureService.stop(context)
            ScreenCaptureService.stop(context)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            NativeCore.nativeCloseMediaSession(handle)
        }
    }
}
