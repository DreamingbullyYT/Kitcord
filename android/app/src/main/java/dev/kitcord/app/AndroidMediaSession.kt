package dev.kitcord.app

import android.content.Context

/**
 * Owns one native media handle for the lifetime of a call/media session.
 * Audio and screen capture workers use the same handle.
 */
class AndroidMediaSession : AutoCloseable {
    val handle: Long = NativeCore.nativeOpenMediaSession()

    init {
        check(handle > 0L) { "Native media session could not be opened" }
    }

    fun startAudio(context: Context) {
        CallAudioService.start(context, handle)
    }

    fun stopAudio(context: Context) {
        CallAudioService.stop(context)
    }

    fun closeScreenCapture(context: Context) {
        ScreenCaptureService.stop(context)
    }

    override fun close() {
        NativeCore.nativeCloseMediaSession(handle)
    }
}
