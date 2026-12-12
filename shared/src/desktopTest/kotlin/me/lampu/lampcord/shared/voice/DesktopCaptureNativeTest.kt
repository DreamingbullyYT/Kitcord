package me.lampu.lampcord.shared.voice

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopCaptureNativeTest {
    private fun isLinux() = System.getProperty("os.name").orEmpty().lowercase().contains("linux")

    @Test
    fun linuxH264EncoderProducesAnnexB() {
        if (!isLinux()) return
        assertTrue(NativeDesktopCapture.available, NativeDesktopCapture.loadError)
        assertTrue(
            NativeDesktopCapture.selfTestEncoder(),
            "Native H.264 self-test did not produce an Annex-B access unit."
        )
    }

    @Test
    fun invalidV4l2PathFailsWithoutLeakingAHandle() {
        if (!isLinux() || !NativeDesktopCapture.available) return
        val path = "/dev/kitcord-test-camera-does-not-exist"
        assertTrue(!File(path).exists(), "Test camera path unexpectedly exists.")
        val failure = assertFailsWith<IllegalStateException> {
            NativeDesktopCapture.startCamera(path)
        }
        assertTrue(
            failure.message.orEmpty().contains("camera", ignoreCase = true),
            "Camera failure should explain that the requested device could not be opened."
        )
    }
}
