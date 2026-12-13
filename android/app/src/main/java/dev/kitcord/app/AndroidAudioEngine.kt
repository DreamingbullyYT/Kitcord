package dev.kitcord.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android device I/O for one active call. Each native block is 20 ms of 48 kHz mono PCM16.
 *
 * The caller must obtain RECORD_AUDIO permission before start(). This class never requests
 * permissions itself and never starts recording from construction.
 */
class AndroidAudioEngine(
    private val context: Context,
    private val mediaHandle: Long,
) : AutoCloseable {
    companion object {
        const val SAMPLE_RATE = 48_000
        const val SAMPLES_PER_FRAME = 960
        private const val BYTES_PER_SAMPLE = 2
    }

    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val input = ShortArray(SAMPLES_PER_FRAME)
    private val output = ShortArray(SAMPLES_PER_FRAME)

    private val record: AudioRecord
    private val track: AudioTrack
    private var captureWorker: Thread? = null
    private var playbackWorker: Thread? = null

    init {
        check(mediaHandle > 0L) { "Invalid native media session" }
        check(
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        ) { "Microphone permission has not been granted" }

        val inputFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val outputFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val inputMinimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val outputMinimum = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(inputMinimum > 0) { "Android microphone format is unavailable" }
        check(outputMinimum > 0) { "Android output format is unavailable" }

        record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(inputFormat)
            .setBufferSizeInBytes(maxOf(inputMinimum, SAMPLES_PER_FRAME * BYTES_PER_SAMPLE * 4))
            .build()

        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(outputFormat)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(outputMinimum, SAMPLES_PER_FRAME * BYTES_PER_SAMPLE * 4))
            .build()

        check(record.state == AudioRecord.STATE_INITIALIZED) {
            "Android microphone could not be initialized"
        }
        check(track.state == AudioTrack.STATE_INITIALIZED) {
            "Android audio output could not be initialized"
        }
    }

    @Synchronized
    fun start() {
        check(!closed.get()) { "Audio engine is closed" }
        check(running.compareAndSet(false, true)) { "Audio engine is already running" }
        try {
            record.startRecording()
            track.play()
            playbackWorker = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                playbackLoop()
            }, "kitcord-android-playback").apply {
                start()
            }
            captureWorker = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                captureLoop()
            }, "kitcord-android-capture").apply {
                start()
            }
        } catch (error: Throwable) {
            running.set(false)
            runCatching { record.stop() }
            runCatching { track.pause() }
            throw error
        }
    }

    private fun captureLoop() {
        var filled = 0
        while (running.get()) {
            val read = record.read(
                input,
                filled,
                SAMPLES_PER_FRAME - filled,
                AudioRecord.READ_BLOCKING,
            )
            if (read < 0) {
                running.set(false)
                break
            }
            if (read == 0) continue

            filled += read
            if (filled < SAMPLES_PER_FRAME) continue

            val status = NativeCore.nativePushMicrophonePcm16(mediaHandle, input)
            if (status < 0) {
                running.set(false)
                break
            }
            // Status 1 means the native queue is full; drop this 20 ms block without blocking.
            filled = 0
        }
    }

    private fun playbackLoop() {
        while (running.get()) {
            val available = NativeCore.nativePullPlaybackPcm16(mediaHandle, output)
            if (available < 0) {
                running.set(false)
                break
            }
            if (available == 0) output.fill(0)

            var offset = 0
            while (offset < output.size && running.get()) {
                val written = track.write(
                    output,
                    offset,
                    output.size - offset,
                    AudioTrack.WRITE_BLOCKING,
                )
                if (written <= 0) {
                    running.set(false)
                    break
                }
                offset += written
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        runCatching { record.stop() }
        runCatching { track.pause() }
        joinWorker(captureWorker)
        joinWorker(playbackWorker)
        captureWorker = null
        playbackWorker = null
        record.release()
        track.release()
    }

    private fun joinWorker(thread: Thread?) {
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(1_000) }
        }
    }
}
