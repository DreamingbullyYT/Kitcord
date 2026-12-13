package dev.kitcord.app

/**
 * Minimal JNI contract for the Rust core.
 *
 * The Android app owns UI and OS permissions. Keep this class free of Activity references
 * so the native boundary can be exercised independently of Compose.
 */
object NativeCore {
    init {
        System.loadLibrary("kitcord_android_core")
    }

    external fun nativeVersion(): String
    external fun nativeInitialState(): String
    external fun nativeProtocolModuleCount(): Int
}
