package dev.kitcord.app

/**
 * Narrow JNI boundary. Android owns permission/lifecycle and media devices;
 * Rust owns bounded queues and the portable media pipeline.
 */
object NativeCore {
    init {
        System.loadLibrary("kitcord_android_core")
    }

    external fun nativeVersion(): String
    external fun nativeInitialState(): String
    external fun nativeProtocolModuleCount(): Int

    external fun nativeOpenMediaSession(): Long
    external fun nativeCloseMediaSession(handle: Long)
    external fun nativeStartVoice(
        handle: Long,
        channel: Long,
        guild: Long,
        user: Long,
        peer: Long,
        session: String,
        token: String,
        endpoint: String,
    ): Int
    external fun nativeVoiceStatus(handle: Long): Int
    external fun nativeSetCameraGeneration(handle: Long, generation: Long): Int
    external fun nativeStopVoice(handle: Long)

    external fun nativeStartScreenStream(
        handle: Long,
        channel: Long,
        guild: Long,
        user: Long,
        peer: Long,
        session: String,
        token: String,
        endpoint: String,
        width: Int,
        height: Int,
        fps: Int,
    ): Int
    external fun nativeScreenStreamStatus(handle: Long): Int
    external fun nativeStopScreenStream(handle: Long)

    /** Returns 0 on success, 1 when the bounded queue is full, or a negative error code. */
    external fun nativePushMicrophonePcm16(handle: Long, samples: ShortArray): Int

    /** Returns 960 when a frame is available, 0 when silence was written, or a negative error code. */
    external fun nativePullPlaybackPcm16(handle: Long, samples: ShortArray): Int

    external fun nativePushCameraRgb(
        handle: Long,
        width: Int,
        height: Int,
        pixels: ByteArray,
    ): Int

    external fun nativePushScreenRgba(
        handle: Long,
        width: Int,
        height: Int,
        stride: Int,
        pixels: ByteArray,
    ): Int
}
