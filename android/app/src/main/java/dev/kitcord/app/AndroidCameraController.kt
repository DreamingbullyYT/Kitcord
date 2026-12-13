package dev.kitcord.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Explicit Camera2 capture adapter.
 *
 * The user-facing layer must obtain CAMERA permission before constructing this class and must
 * stop the controller when camera sharing ends. YUV_420_888 is converted to bounded RGB24
 * frames and handed to the native media queue; no frames are stored on disk.
 */
class AndroidCameraController(
    private val context: Context,
    private val mediaHandle: Long,
    private val preferFrontCamera: Boolean = true,
    private val onError: (String) -> Unit = {},
) : Closeable {
    companion object {
        private const val MAX_WIDTH = 1280
        private const val MAX_HEIGHT = 720
    }

    private val closed = AtomicBoolean(false)
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("kitcord-camera-capture").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var device: CameraDevice? = null
    @Volatile private var captureSession: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null

    fun start() {
        check(mediaHandle > 0L) { "Invalid native media session" }
        check(!closed.get()) { "Camera controller is closed" }
        check(
            context.checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        ) { "Camera permission has not been granted" }

        val cameraId = chooseCameraId()
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        ) ?: throw IllegalStateException("Camera does not expose a stream configuration map")

        val size = map.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width % 2 == 0 && it.height % 2 == 0 }
            ?.filter { it.width <= MAX_WIDTH && it.height <= MAX_HEIGHT }
            ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: throw IllegalStateException("Camera has no supported 720p-or-lower YUV output")

        val imageReader = ImageReader.newInstance(
            size.width,
            size.height,
            ImageFormat.YUV_420_888,
            2,
        )
        reader = imageReader
        imageReader.setOnImageAvailableListener({ source ->
            source.acquireLatestImage()?.use(::submitImage)
        }, handler)

        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed.get()) {
                    camera.close()
                    return
                }
                device = camera
                createSession(camera, imageReader.surface)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                device = null
                captureSession = null
                report("Camera disconnected")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                device = null
                captureSession = null
                report("Camera failed with error $error")
            }
        }, handler)
    }

    private fun chooseCameraId(): String {
        val wanted = if (preferFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val fallback = if (wanted == CameraCharacteristics.LENS_FACING_FRONT) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        val ids = manager.cameraIdList
        return ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wanted
        } ?: ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == fallback
        } ?: throw IllegalStateException("No usable camera was found")
    }

    private fun createSession(camera: CameraDevice, surface: Surface) {
        camera.createCaptureSession(
            listOf(surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closed.get()) {
                        session.close()
                        return
                    }
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                        )
                    }.build()
                    runCatching {
                        session.setRepeatingRequest(request, null, handler)
                    }.onSuccess {
                        captureSession = session
                    }.onFailure {
                        session.close()
                        report("Could not start camera capture")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    report("Camera capture session could not be configured")
                }
            },
            handler,
        )
    }

    private fun submitImage(image: Image) {
        if (closed.get() || image.format != ImageFormat.YUV_420_888 || image.planes.size != 3) {
            return
        }
        val rgb = runCatching { yuv420ToRgb(image) }.getOrElse {
            report("Camera frame could not be converted")
            return
        }
        val status = NativeCore.nativePushCameraRgb(
            mediaHandle,
            image.width,
            image.height,
            rgb,
        )
        if (status < 0) {
            report("Native camera queue rejected the frame ($status)")
            close()
        }
        // Status 1 means the bounded one-frame queue is full; drop this frame rather than block.
    }

    private fun yuv420ToRgb(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        require(width in 1..MAX_WIDTH && height in 1..MAX_HEIGHT)
        val outputSize = Math.multiplyExact(Math.multiplyExact(width, height), 3)
        val output = ByteArray(outputSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer.duplicate()
        val uBuffer = uPlane.buffer.duplicate()
        val vBuffer = vPlane.buffer.duplicate()

        val yBase = yBuffer.position()
        val uBase = uBuffer.position()
        val vBase = vBuffer.position()

        var target = 0
        for (row in 0 until height) {
            val yRow = yBase + row * yPlane.rowStride
            val uvRow = row / 2
            val uRow = uBase + uvRow * uPlane.rowStride
            val vRow = vBase + uvRow * vPlane.rowStride

            for (column in 0 until width) {
                val y = yBuffer.get(yRow + column).toInt() and 0xff
                val uvColumn = column / 2
                val u = (uBuffer.get(uRow + uvColumn * uPlane.pixelStride).toInt() and 0xff) - 128
                val v = (vBuffer.get(vRow + uvColumn * vPlane.pixelStride).toInt() and 0xff) - 128

                val luminance = max(0, y - 16)
                val red = (298 * luminance + 409 * v + 128) shr 8
                val green = (298 * luminance - 100 * u - 208 * v + 128) shr 8
                val blue = (298 * luminance + 516 * u + 128) shr 8

                output[target++] = red.coerceIn(0, 255).toByte()
                output[target++] = green.coerceIn(0, 255).toByte()
                output[target++] = blue.coerceIn(0, 255).toByte()
            }
        }
        return output
    }

    private fun report(message: String) {
        if (!closed.get()) onError(message)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            captureSession?.close()
            captureSession = null
            device?.close()
            device = null
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
            reader = null
            thread.quitSafely()
        }
    }
}
