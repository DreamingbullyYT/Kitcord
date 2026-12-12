package me.lampu.lampcord

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.graphics.SurfaceTexture
import android.util.Size
import me.lampu.lampcord.shared.state.VoiceStore
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Surface-input H.264 capture used by the voice foreground service.
 *
 * The camera and screen have independent encoders because Discord routes the camera through the
 * call RTC connection and Go Live through a separate RTC/DAVE group.
 */
internal class AndroidVideoCaptureEngine(
    context: Context,
    private val store: VoiceStore,
    private val onError: (String) -> Unit,
    private val onScreenStopped: () -> Unit
) {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("KitcordVideoCapture").apply { start() }
    private val handler = Handler(thread.looper)
    private val keyframeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cameraEncoder: H264SurfaceEncoder? = null
    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var cameraSession: CameraCaptureSession? = null

    @Volatile private var screenEncoder: H264SurfaceEncoder? = null
    @Volatile private var screenProjection: MediaProjection? = null
    @Volatile private var screenDisplay: VirtualDisplay? = null
    @Volatile private var projectionCallback: MediaProjection.Callback? = null
    @Volatile private var screenAudioRecord: AudioRecord? = null
    @Volatile private var screenAudioRunning = false
    @Volatile private var screenAudioThread: Thread? = null

    init {
        keyframeScope.launch {
            store.videoKeyframeRequests.collect { screenContent ->
                if (screenContent) screenEncoder?.requestSyncFrame()
                else cameraEncoder?.requestSyncFrame()
            }
        }
    }

    val cameraActive: Boolean get() = cameraEncoder != null
    val screenActive: Boolean get() = screenProjection != null

    @Synchronized
    fun startCamera() {
        stopCamera()
        check(appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            "Camera permission is required."
        }

        val manager = appContext.getSystemService(CameraManager::class.java)
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        } ?: manager.cameraIdList.firstOrNull()
            ?: error("No camera is available on this device.")

        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("The selected camera does not expose a video stream configuration.")
        val size = chooseCameraSize(map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty())
        val encoder = H264SurfaceEncoder(
            width = size.width,
            height = size.height,
            bitrate = 2_500_000,
            frameRate = 30,
            onFrame = store::sendCameraFrame,
            onFailure = onError
        )
        cameraEncoder = encoder
        val input = try {
            encoder.start()
        } catch (error: Throwable) {
            cameraEncoder = null
            throw error
        }

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (cameraEncoder !== encoder) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    try {
                        device.createCaptureSession(
                            listOf(input),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (cameraEncoder !== encoder || cameraDevice !== device) {
                                        session.close()
                                        return
                                    }
                                    cameraSession = session
                                    try {
                                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                            addTarget(input)
                                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                            set(
                                                CaptureRequest.CONTROL_AF_MODE,
                                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                            )
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                        }.build()
                                        session.setRepeatingRequest(request, null, handler)
                                    } catch (error: Throwable) {
                                        onError("Could not start the camera stream: " + error.message.orEmpty())
                                        stopCamera()
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    session.close()
                                    onError("The camera rejected the video encoder surface.")
                                    stopCamera()
                                }
                            },
                            handler
                        )
                    } catch (error: Throwable) {
                        onError("Could not configure the camera: " + error.message.orEmpty())
                        stopCamera()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (cameraDevice === device) {
                        cameraDevice = null
                        onError("The camera disconnected.")
                        stopCamera()
                    }
                }

                override fun onError(device: CameraDevice, errorCode: Int) {
                    device.close()
                    onError("The camera stopped with error " + errorCode + ".")
                    stopCamera()
                }
            }, handler)
        } catch (error: Throwable) {
            stopCamera()
            throw error
        }
    }

    @Synchronized
    fun stopCamera() {
        val session = cameraSession
        cameraSession = null
        runCatching { session?.stopRepeating() }
        runCatching { session?.abortCaptures() }
        runCatching { session?.close() }

        val device = cameraDevice
        cameraDevice = null
        runCatching { device?.close() }

        val encoder = cameraEncoder
        cameraEncoder = null
        runCatching { encoder?.stop() }
    }

    @Synchronized
    fun startScreenShare(resultCode: Int, resultData: android.content.Intent) {
        stopScreenShare(notify = false)
        val manager = appContext.getSystemService(MediaProjectionManager::class.java)
        val projection = manager.getMediaProjection(resultCode, resultData)
            ?: error("Android did not grant a screen-capture session.")

        val (width, height, density) = screenDimensions()
        val encoder = H264SurfaceEncoder(
            width = width,
            height = height,
            bitrate = 3_500_000,
            frameRate = 30,
            onFrame = store::sendScreenFrame,
            onFailure = onError
        )
        screenEncoder = encoder
        val surface = try {
            encoder.start()
        } catch (error: Throwable) {
            screenEncoder = null
            projection.stop()
            throw error
        }

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (screenProjection !== projection) return
                screenProjection = null
                stopScreenAudio()
                screenDisplay?.release()
                screenDisplay = null
                screenEncoder?.stop()
                screenEncoder = null
                projectionCallback = null
                onScreenStopped()
            }
        }
        projectionCallback = callback
        screenProjection = projection
        projection.registerCallback(callback, handler)
        try {
            screenDisplay = projection.createVirtualDisplay(
                "Kitcord screen share",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                handler
            ) ?: error("Android could not create the virtual display.")
            try {
                startScreenAudio(projection)
            } catch (audioError: Throwable) {
                // Screen video stays active if a source app or device forbids playback capture.
                store.error = "Screen video is active, but system audio capture is unavailable: " +
                    audioError.message.orEmpty()
            }
        } catch (error: Throwable) {
            stopScreenShare(notify = false)
            throw error
        }
    }

    @Synchronized
    fun stopScreenShare(notify: Boolean = false) {
        stopScreenAudio()
        val projection = screenProjection
        screenProjection = null

        val callback = projectionCallback
        projectionCallback = null
        if (projection != null && callback != null) {
            runCatching { projection.unregisterCallback(callback) }
        }

        screenDisplay?.release()
        screenDisplay = null

        val encoder = screenEncoder
        screenEncoder = null
        runCatching { encoder?.stop() }

        runCatching { projection?.stop() }
        if (notify) onScreenStopped()
    }

    /**
     * Captures permitted application/game playback from the same user-approved MediaProjection.
     * Android requires API 29+, RECORD_AUDIO, and the source app's playback-capture policy.
     * Failure is non-fatal: video sharing continues without system audio.
     */
    private fun startScreenAudio(projection: MediaProjection) {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "System audio sharing requires Android 10 or later."
        }
        stopScreenAudio()
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48_000)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minimum = AudioRecord.getMinBufferSize(
            48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        check(minimum > 0) { "Android could not determine the system audio buffer size ($minimum)." }
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setBufferSizeInBytes(maxOf(minimum, 1920 * 2))
            .build()
        check(record.state == AudioRecord.STATE_INITIALIZED) {
            record.release()
            "Android could not initialize system audio capture."
        }
        try {
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Android did not start system audio capture."
            }
        } catch (failure: Throwable) {
            record.release()
            throw failure
        }

        screenAudioRecord = record
        screenAudioRunning = true
        screenAudioThread = Thread({
            val samples = ShortArray(1920) // 20 ms of 48 kHz stereo PCM.
            try {
                while (screenAudioRunning) {
                    var offset = 0
                    while (offset < samples.size && screenAudioRunning) {
                        val count = record.read(
                            samples, offset, samples.size - offset, AudioRecord.READ_BLOCKING
                        )
                        if (!screenAudioRunning) break
                        if (count == AudioRecord.ERROR_DEAD_OBJECT ||
                            count == AudioRecord.ERROR_INVALID_OPERATION
                        ) {
                            throw IllegalStateException("Android system audio recorder stopped ($count).")
                        }
                        check(count > 0) { "Android system audio read failed ($count)." }
                        offset += count
                    }
                    if (screenAudioRunning && offset == samples.size) {
                        store.sendScreenAudio(samples)
                    }
                    samples.fill(0)
                }
            } catch (failure: Throwable) {
                if (screenAudioRunning) {
                    store.error = "System audio sharing stopped; screen video will continue: " +
                        failure.message.orEmpty()
                }
                screenAudioRunning = false
            } finally {
                samples.fill(0)
            }
        }, "KitcordScreenAudio").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    private fun stopScreenAudio() {
        screenAudioRunning = false
        val record = screenAudioRecord
        screenAudioRecord = null
        runCatching { record?.stop() }
        val worker = screenAudioThread
        screenAudioThread = null
        if (worker != null && worker !== Thread.currentThread()) {
            // AudioRecord.stop() unblocks READ_BLOCKING; wait before releasing native buffers.
            runCatching { worker.join() }
        }
        runCatching { record?.release() }
    }

    @Synchronized
    fun stopAll() {
        stopCamera()
        stopScreenShare(notify = false)
        keyframeScope.cancel()
        thread.quitSafely()
    }

    private fun chooseCameraSize(sizes: List<Size>): Size {
        require(sizes.isNotEmpty()) { "The camera exposes no compatible video output size." }
        val bounded = sizes.filter { it.width <= 1280 && it.height <= 720 && it.width % 2 == 0 && it.height % 2 == 0 }
        return (bounded.ifEmpty { sizes.filter { it.width % 2 == 0 && it.height % 2 == 0 } })
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun screenDimensions(): Triple<Int, Int, Int> {
        val manager = appContext.getSystemService(WindowManager::class.java)
        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            manager.maximumWindowMetrics.bounds
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            manager.defaultDisplay.getRealMetrics(metrics)
            android.graphics.Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        val maxDimension = maxOf(bounds.width(), bounds.height()).coerceAtLeast(2)
        val scale = minOf(1f, 1280f / maxDimension)
        val width = ((bounds.width() * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val height = ((bounds.height() * scale).toInt() / 2 * 2).coerceAtLeast(2)
        return Triple(width, height, appContext.resources.displayMetrics.densityDpi)
    }
}

private class H264SurfaceEncoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val frameRate: Int,
    private val onFrame: (ByteArray, Int) -> Boolean,
    private val onFailure: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var inputSurface: Surface? = null
    private var outputThread: Thread? = null
    @Volatile private var codecConfig = ByteArray(0)

    fun start(): Surface {
        check(width >= 2 && height >= 2 && width % 2 == 0 && height % 2 == 0)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()
            codec = encoder
            inputSurface = surface
            running.set(true)
            outputThread = Thread({ drain(encoder) }, "KitcordH264Output").apply {
                isDaemon = true
                start()
            }
            return surface
        } catch (error: Throwable) {
            runCatching { encoder.release() }
            throw error
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                when (val index = encoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> readCodecConfig(encoder.outputFormat)
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> if (index >= 0) {
                        try {
                            val buffer = encoder.getOutputBuffer(index)
                            if (buffer != null && info.size > 0) {
                                val bytes = ByteArray(info.size)
                                val view = buffer.duplicate()
                                view.position(info.offset)
                                view.limit(info.offset + info.size)
                                view.get(bytes)
                                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                    codecConfig = annexB(bytes)
                                } else {
                                    var frame = annexB(bytes)
                                    if (containsNal(frame, 5) && codecConfig.isNotEmpty() &&
                                        (!containsNal(frame, 7) || !containsNal(frame, 8))
                                    ) {
                                        // H.264 decoders need both SPS and PPS before an IDR.
                                        // Some encoders include one parameter set but omit the other.
                                        frame = codecConfig + frame
                                    }
                                    val timestamp90k = ((info.presentationTimeUs * 90L) / 1000L).toInt()
                                    runCatching { onFrame(frame, timestamp90k) }
                                }
                            }
                        } finally {
                            encoder.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (running.get()) onFailure("The H.264 encoder stopped: " + error.message.orEmpty())
        }
    }

    private fun readCodecConfig(format: MediaFormat) {
        val output = ByteArrayOutputStream()
        listOf("csd-0", "csd-1").forEach { key ->
            val buffer = runCatching { format.getByteBuffer(key) }.getOrNull() ?: return@forEach
            val bytes = ByteArray(buffer.remaining())
            buffer.duplicate().get(bytes)
            if (bytes.isNotEmpty()) output.write(annexB(bytes))
        }
        if (output.size() > 0) codecConfig = output.toByteArray()
    }

    fun requestSyncFrame() {
        val encoder = codec ?: return
        runCatching {
            encoder.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }
    }

    fun stop() {
        running.set(false)
        outputThread?.let { worker ->
            // dequeueOutputBuffer uses a bounded 10 ms wait. Do not release the codec while
            // its drain thread may still be reading an output buffer.
            if (worker !== Thread.currentThread()) runCatching { worker.join() }
        }
        outputThread = null

        val encoder = codec
        codec = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }

        inputSurface?.release()
        inputSurface = null
        codecConfig = ByteArray(0)
    }

    private fun annexB(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return ByteArray(0)
        if (startCodeLength(bytes, 0) != 0) return bytes

        for (lengthBytes in 4 downTo 1) {
            var offset = 0
            val output = ByteArrayOutputStream(bytes.size + 32)
            var valid = true
            while (offset < bytes.size) {
                if (offset + lengthBytes > bytes.size) {
                    valid = false
                    break
                }
                var size = 0L
                repeat(lengthBytes) { i -> size = (size shl 8) or (bytes[offset + i].toLong() and 0xffL) }
                offset += lengthBytes
                if (size <= 0 || size > (bytes.size - offset).toLong()) {
                    valid = false
                    break
                }
                output.write(byteArrayOf(0, 0, 0, 1))
                output.write(bytes, offset, size.toInt())
                offset += size.toInt()
            }
            if (valid && offset == bytes.size && output.size() > 0) return output.toByteArray()
        }
        return byteArrayOf(0, 0, 0, 1) + bytes
    }

    private fun startCodeLength(bytes: ByteArray, offset: Int): Int = when {
        offset + 3 < bytes.size && bytes[offset] == 0.toByte() &&
            bytes[offset + 1] == 0.toByte() && bytes[offset + 2] == 0.toByte() &&
            bytes[offset + 3] == 1.toByte() -> 4
        offset + 2 < bytes.size && bytes[offset] == 0.toByte() &&
            bytes[offset + 1] == 0.toByte() && bytes[offset + 2] == 1.toByte() -> 3
        else -> 0
    }

    private fun containsNal(bytes: ByteArray, type: Int): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            val prefix = startCodeLength(bytes, offset)
            if (prefix != 0 && offset + prefix < bytes.size) {
                if ((bytes[offset + prefix].toInt() and 0x1f) == type) return true
                offset += prefix
            } else {
                offset++
            }
        }
        return false
    }
}
