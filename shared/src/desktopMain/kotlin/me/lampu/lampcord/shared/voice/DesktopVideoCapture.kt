package me.lampu.lampcord.shared.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.lampu.lampcord.shared.state.VoiceStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.IdentityHashMap

/** Loads the optional Linux capture JNI library from the packaged desktop resources. */
internal object NativeDesktopCapture {
    private val loadErrorValue: String?
    val available: Boolean

    init {
        var failure: String? = null
        var loaded = false
        if (System.getProperty("os.name").orEmpty().lowercase().contains("linux")) {
            try {
                val directory = Files.createTempDirectory("kitcord-capture-")
                directory.toFile().deleteOnExit()
                val manifest = checkNotNull(javaClass.getResourceAsStream("/capture/capture-libraries.txt")) {
                    "Linux capture library manifest is missing from this build."
                }
                val libraries = manifest.bufferedReader().useLines { lines ->
                    lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
                }
                check(libraries.any { it == System.mapLibraryName("lampcord_capture") }) {
                    "Linux capture library is missing from the packaged resource manifest."
                }
                for (library in libraries) {
                    require(library.matches(Regex("[A-Za-z0-9._+-]+"))) {
                        "Invalid native capture library name."
                    }
                    val resource = checkNotNull(javaClass.getResourceAsStream("/capture/$library")) {
                        "Linux capture dependency is missing: $library"
                    }
                    val file = directory.resolve(library)
                    resource.use { input -> Files.newOutputStream(file).use { output -> input.copyTo(output) } }
                    file.toFile().deleteOnExit()
                }
                val library = directory.resolve(System.mapLibraryName("lampcord_capture"))
                System.load(library.toAbsolutePath().toString())
                loaded = true
            } catch (error: Throwable) {
                failure = error.message ?: error::class.simpleName ?: "Unknown native capture error"
            }
        } else {
            failure = "Linux video capture is only available in the Linux desktop build."
        }
        loadErrorValue = failure
        available = loaded
    }

    val loadError: String get() = loadErrorValue ?: "Linux video capture is unavailable."

    external fun startScreen(): Long
    external fun startCamera(device: String): Long
    external fun pollFrame(handle: Long): ByteArray?
    external fun requestKeyframe(handle: Long)
    external fun stop(handle: Long)
    external fun selfTestEncoder(): Boolean
}

/**
 * Pumps native H.264 frames into the existing, independently encrypted voice and Go Live
 * transports. The native side owns capture and encoding; Kotlin owns lifecycle and sending.
 */
internal class DesktopVideoCaptureEngine(private val store: VoiceStore) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cameraHandle = 0L
    @Volatile private var screenHandle = 0L
    private var cameraJob: Job? = null
    private var screenJob: Job? = null
    private var keyframeJob: Job? = null
    private var cameraStateJob: Job? = null
    private var screenStateJob: Job? = null

    init {
        keyframeJob = scope.launch {
            store.videoKeyframeRequests.collect { screen ->
                val handle = if (screen) screenHandle else cameraHandle
                if (handle != 0L) runCatching { NativeDesktopCapture.requestKeyframe(handle) }
            }
        }
        // A voice disconnect can happen outside the capture buttons (for example, remote
        // removal from a call). Do not leave a webcam or portal session running in that case.
        cameraStateJob = scope.launch {
            androidx.compose.runtime.snapshotFlow { store.cameraEnabled }.collect { enabled ->
                if (!enabled) stopCameraNative()
            }
        }
        screenStateJob = scope.launch {
            androidx.compose.runtime.snapshotFlow { store.screenShareEnabled }.collect { enabled ->
                if (!enabled) stopScreenNative()
            }
        }
    }

    suspend fun startCamera() = withContext(Dispatchers.IO) {
        check(NativeDesktopCapture.available) { NativeDesktopCapture.loadError }
        if (cameraHandle != 0L) return@withContext
        val handle = NativeDesktopCapture.startCamera("")
        check(handle != 0L) { "The Linux camera capture backend could not start." }
        // The user may have stopped the camera or left the call while the native device
        // was opening. Never attach a late handle to a stopped session.
        if (!store.cameraEnabled || !store.isVoiceConnected) {
            NativeDesktopCapture.stop(handle)
            return@withContext
        }
        cameraHandle = handle
        cameraJob?.cancel()
        cameraJob = scope.launch { pumpFrames(handle, screen = false) }
    }

    suspend fun startScreen() = withContext(Dispatchers.IO) {
        check(NativeDesktopCapture.available) { NativeDesktopCapture.loadError }
        if (screenHandle != 0L) return@withContext
        // The native portal flow presents the compositor's monitor/window selection dialog.
        val handle = NativeDesktopCapture.startScreen()
        check(handle != 0L) { "The Linux screen-capture backend could not start." }
        // The portal can take several seconds (or be cancelled). A late approval must not
        // resurrect sharing after the user has stopped it or left the call.
        if (!store.screenShareEnabled || !store.isVoiceConnected) {
            NativeDesktopCapture.stop(handle)
            return@withContext
        }
        screenHandle = handle
        screenJob?.cancel()
        screenJob = scope.launch { pumpFrames(handle, screen = true) }
    }

    fun stopCamera() {
        store.setCameraTransmissionEnabled(false)
        stopCameraNative()
    }

    fun stopScreen() {
        store.stopScreenShare()
        stopScreenNative()
    }

    private fun stopCameraNative() {
        val old = cameraHandle
        cameraHandle = 0L
        cameraJob?.cancel()
        cameraJob = null
        if (old != 0L) runCatching { NativeDesktopCapture.stop(old) }
    }

    private fun stopScreenNative() {
        val old = screenHandle
        screenHandle = 0L
        screenJob?.cancel()
        screenJob = null
        if (old != 0L) runCatching { NativeDesktopCapture.stop(old) }
    }

    private suspend fun pumpFrames(handle: Long, screen: Boolean) {
        while (true) {
            val current = if (screen) screenHandle else cameraHandle
            if (current != handle) break
            val packet = try {
                NativeDesktopCapture.pollFrame(handle)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                store.error = "Linux video capture stopped: " + error.message.orEmpty()
                if (screen) store.stopScreenShare() else store.setCameraTransmissionEnabled(false)
                break
            }
            if (packet == null || packet.size <= 4) {
                delay(4)
                continue
            }
            val timestamp = ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.BIG_ENDIAN).int
            val frame = packet.copyOfRange(4, packet.size)
            val sent = if (screen) store.sendScreenFrame(frame, timestamp)
                else store.sendCameraFrame(frame, timestamp)
            if (!sent) delay(2)
        }
    }

    override fun close() {
        if (store.cameraEnabled) store.setCameraTransmissionEnabled(false)
        if (store.screenShareEnabled) store.stopScreenShare()
        stopCameraNative()
        stopScreenNative()
        keyframeJob?.cancel()
        cameraStateJob?.cancel()
        screenStateJob?.cancel()
        scope.cancel()
    }
}


/**
 * VoiceArea and VoiceConnectionPanel may be visible simultaneously. They must share one capture
 * engine for a VoiceStore; otherwise disposing either composable could stop the other's capture.
 */
internal object DesktopVideoCaptureEngines {
    private data class Entry(val engine: DesktopVideoCaptureEngine, var references: Int)
    private val lock = Any()
    private val entries = IdentityHashMap<VoiceStore, Entry>()

    fun acquire(store: VoiceStore): DesktopVideoCaptureEngine = synchronized(lock) {
        val existing = entries[store]
        if (existing != null) {
            existing.references++
            existing.engine
        } else {
            val engine = DesktopVideoCaptureEngine(store)
            entries[store] = Entry(engine, 1)
            engine
        }
    }

    fun release(store: VoiceStore, engine: DesktopVideoCaptureEngine) {
        val dispose = synchronized(lock) {
            val entry = entries[store]
            if (entry == null || entry.engine !== engine) {
                false
            } else if (--entry.references <= 0) {
                entries.remove(store)
                true
            } else {
                false
            }
        }
        if (dispose) engine.close()
    }
}
