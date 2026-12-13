package dev.kitcord.app

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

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

    fun stopAudio(context: Context) {
        CallAudioService.stop(context)
    }

    fun startCamera(context: Context, preferFrontCamera: Boolean = true) {
        check(!closed.get()) { "Media session is closed" }
        CameraCaptureService.start(context, handle, preferFrontCamera)
    }

    fun stopCamera(context: Context) {
        CameraCaptureService.stop(context)
    }

    fun startScreenCapture(
        requester: ScreenCaptureRequester,
    ) {
        check(!closed.get()) { "Media session is closed" }
        requester.request(handle)
    }

    fun stopScreenCapture(context: Context) {
        ScreenCaptureService.stop(context)
    }

    fun stop(context: Context) {
        if (!closed.get()) {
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
