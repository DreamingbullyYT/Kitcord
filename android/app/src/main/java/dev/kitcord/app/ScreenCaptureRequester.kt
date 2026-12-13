package dev.kitcord.app

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Launches the system consent UI. The returned token is passed to the foreground service once;
 * Android owns the prompt and the user may cancel it.
 */
class ScreenCaptureRequester(
    private val activity: ComponentActivity,
    private val onCancelled: () -> Unit = {},
) {
    private data class Pending(
        val mediaHandle: Long,
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val fps: Int,
        val beforeCapture: (Int, Int) -> Boolean,
    )

    private var pending: Pending? = null

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val request = pending
        pending = null
        val data = result.data
        if (request == null || result.resultCode != Activity.RESULT_OK || data == null) {
            onCancelled()
            return@registerForActivityResult
        }
        if (!request.beforeCapture(request.width, request.height)) {
            onCancelled()
            return@registerForActivityResult
        }
        ScreenCaptureService.start(
            activity,
            result.resultCode,
            data,
            request.mediaHandle,
            request.width,
            request.height,
            request.densityDpi,
        )
    }

    /**
     * [beforeCapture] configures the Rust encoder/Go Live transport with the exact selected
     * dimensions before the MediaProjection service begins sending frames.
     */
    fun request(
        mediaHandle: Long,
        fps: Int = 30,
        beforeCapture: (width: Int, height: Int) -> Boolean = { _, _ -> true },
    ) {
        require(mediaHandle > 0L)
        require(fps in setOf(15, 30, 60, 90, 120))
        check(pending == null) { "A screen capture request is already in progress" }

        val (screenWidth, screenHeight) = displaySize()
        val scale = min(
            1.0,
            min(3840.0 / screenWidth.toDouble(), 2160.0 / screenHeight.toDouble()),
        )
        val width = (screenWidth * scale).roundToInt().coerceAtLeast(2) and -2
        val height = (screenHeight * scale).roundToInt().coerceAtLeast(2) and -2
        val densityDpi = activity.resources.displayMetrics.densityDpi

        pending = Pending(mediaHandle, width, height, densityDpi, fps, beforeCapture)
        val manager = activity.getSystemService(MediaProjectionManager::class.java)
        launcher.launch(manager.createScreenCaptureIntent())
    }

    private fun displaySize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = activity.windowManager.currentWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }
}
