package com.romanslack.dual_cameras_android

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Display
import android.view.Surface
import io.flutter.view.TextureRegistry
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The front and the back camera, open at the same time unless one of them sleeps. Used on the main
 * thread, where the callbacks are called too. The cameras take a while to open and close, so that
 * happens on the thread of [cameraHandler], which all sessions share to follow one another.
 */
internal class DualCameraSession(
    val id: Long,
    private val context: Context,
    private val cameraHandler: Handler,
    textures: TextureRegistry,
    private val config: SessionConfig,
    private val listener: Listener,
) {
    /** Told about what happens on its own once the cameras are open. */
    interface Listener {
        fun onError(code: String, message: String)
        fun onMaxDurationReached()
        fun onStats(stats: FrameStats)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Encoding and saving take too long for the main and the drawing thread. */
    private val fileExecutor = Executors.newSingleThreadExecutor()
    private val renderer = DualCameraRenderer(
        textures,
        config.resolution,
        DualCameraLayout(config.layout, config.resolution),
        config.reportStats,
        object : DualCameraRenderer.Listener {
            override fun onFailed(error: Exception, lens: CameraLens?) =
                fail("drawing_failed", error, lens)

            override fun onStats(stats: FrameStats) = listener.onStats(stats)
        },
    )

    /** Both, a sleeping one closed. Only written on the thread of [cameraHandler]. */
    @Volatile
    private var cameras: Map<CameraLens, LensCamera> = emptyMap()

    /**
     * The cameras that deliver frames, or will once the session is open. Only written on the main
     * thread.
     */
    @Volatile
    private var awakeLenses: Set<CameraLens> =
        if (config.isSecondaryAwake) CameraLens.entries.toSet() else setOf(config.layout.primary)

    /** Those on their way to join [awakeLenses]. */
    private val wakings = mutableMapOf<CameraLens, Waking>()

    // The next two are only used on the thread of [cameraHandler].
    private val inputs = mutableMapOf<CameraLens, DualCameraRenderer.CameraInput>()
    private val history by lazy { OpeningHistory(context) }
    private var onOpened: ((Result<Unit>) -> Unit)? = null
    private val openTimeout = Runnable {
        fail(
            "camera_error",
            CameraFailedException("The cameras did not start", isPhonesFault = true),
            lens = null,
        )
    }

    /** Only written on the main thread. */
    @Volatile
    private var isClosed = false

    /** Only used on [fileExecutor]. */
    private var recorder: DualCameraRecorder? = null

    /** A camera between its sleep and its first frame. */
    private class Waking(val lens: CameraLens) {
        val onDone = mutableListOf<(Result<Unit>) -> Unit>()

        /** Only written on the main thread. */
        @Volatile
        var isOver = false
    }

    /** What [lens] can do. */
    fun infoOf(lens: CameraLens): LensInfo {
        val camera = cameras.getValue(lens)
        return LensInfo(
            textureId = renderer.textureIds.getValue(lens),
            minZoom = camera.zoomRange.lower.toDouble(),
            maxZoom = camera.zoomRange.upper.toDouble(),
            hasTorch = camera.hasTorch,
        )
    }

    /** Opens the cameras and calls [onOpened] once they deliver frames, or with what failed. */
    fun open(onOpened: (Result<Unit>) -> Unit) {
        this.onOpened = onOpened
        cameraHandler.post { if (!isClosed) reportFailure { openCameras() } }
    }

    private fun openCameras() {
        val manager = context.getSystemService(CameraManager::class.java)
        val ids = checkNotNull(findCameras(context, manager)) {
            "The phone cannot open both cameras"
        }
        cameras = ids.mapValues { (lens, id) -> createCamera(manager, lens, id) }
        history.onOpening()
        // Counts from here, as the cameras of the session before may take a while to close.
        mainHandler.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
        val lenses = awakeLenses
        var openCount = 0
        lenses.forEach { lens ->
            // Phones want both cameras open before the first one starts.
            cameras.getValue(lens).open {
                if (++openCount == lenses.size) reportFailure { startCameras(lenses) }
            }
        }
    }

    private fun createCamera(manager: CameraManager, lens: CameraLens, id: String) =
        LensCamera(manager, id, cameraHandler) { reportFailure(it, lens) }

    private fun startCameras(lenses: Set<CameraLens>) {
        var startedCount = 0
        val onFirstFrame = {
            if (++startedCount == lenses.size) finishOpening(Result.success(Unit))
        }
        lenses.forEach { startCamera(it, onFirstFrame) }
    }

    /**
     * Starts the open camera of [lens], which calls [onFirstFrame] on the main thread. When the
     * phone refuses that, calls [onRefused]. Without it, the camera fails.
     */
    private fun startCamera(
        lens: CameraLens,
        onFirstFrame: () -> Unit,
        onRefused: (() -> Unit)? = null,
    ) {
        val camera = cameras.getValue(lens)
        val size = camera.frameSizeFor(config.resolution)
        val startWithPreviewFrames = {
            camera.start(openInput(lens, size, onFirstFrame = onFirstFrame), size, onRefused)
        }
        // Not on every phone: an Exynos one names the wrong color range for such frames, which makes
        // the colors too strong, and keeps its frame rate without them.
        // shortcut: goes by the maker; measure the frame rate once others turn out to need them.
        val canUseVideoFrames = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) && history.canUseVideoFrames
        if (!canUseVideoFrames) return startWithPreviewFrames()
        camera.start(openInput(lens, size, camera.sensorOrientation, onFirstFrame), size) {
            reportFailure(lens) {
                // While there is another way to start, the frames may not be at fault.
                if (onRefused == null) history.onVideoFramesRefused()
                startWithPreviewFrames()
            }
        }
    }

    /** Returns the surface for the frames of [lens]. */
    private fun openInput(
        lens: CameraLens,
        size: Size,
        videoSensorOrientation: Int? = null,
        onFirstFrame: () -> Unit,
    ): Surface {
        renderer.runOnDrawingThread {
            inputs.remove(lens)?.let { renderer.closeInput(lens, it) }
            inputs[lens] = renderer.openInput(lens, size, videoSensorOrientation, onFirstFrame)
        }
        return checkNotNull(inputs[lens]) { "Drawing is stuck" }.frames.surface
    }

    private fun reportFailure(lens: CameraLens? = null, block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            reportFailure(error, lens)
        }
    }

    private fun reportFailure(error: Exception, lens: CameraLens?) {
        mainHandler.post { fail("camera_error", error, lens) }
    }

    /**
     * Wakes the camera of [lens], or puts it to sleep, and calls [onDone] once it delivers frames,
     * or no longer does. The other camera goes on.
     */
    fun setAwake(lens: CameraLens, isAwake: Boolean, onDone: (Result<Unit>) -> Unit) =
        if (isAwake) wake(lens, onDone) else putToSleep(lens, onDone)

    private fun wake(lens: CameraLens, onAwake: (Result<Unit>) -> Unit) {
        if (lens in awakeLenses) return onAwake(Result.success(Unit))
        wakings[lens]?.let {
            it.onDone += onAwake
            return
        }
        val waking = Waking(lens)
        waking.onDone += onAwake
        wakings[lens] = waking
        val timeout = CameraFailedException("The camera did not start", isPhonesFault = true)
        mainHandler.postDelayed(
            { finishWaking(waking, Result.failure(timeout)) },
            OPEN_TIMEOUT_MS,
        )
        cameraHandler.post { openCamera(waking) }
    }

    private fun openCamera(waking: Waking) {
        val lens = waking.lens
        val sleeping = cameras.getValue(lens)
        // It may still be falling asleep.
        sleeping.close {
            if (waking.isOver) return@close
            reportFailure(lens) {
                check(!history.isHopeless) { "The phone cannot open both cameras" }
                val manager = context.getSystemService(CameraManager::class.java)
                val camera = createCamera(manager, lens, sleeping.cameraId)
                cameras = cameras + (lens to camera)
                history.onOpening()
                camera.open { reportFailure(lens) { startNextToOther(waking) } }
            }
        }
    }

    private fun startNextToOther(waking: Waking) {
        val lens = waking.lens
        val onFirstFrame = { finishWaking(waking, Result.success(Unit)) }
        startCamera(lens, onFirstFrame) {
            if (!waking.isOver) {
                reportFailure(lens) {
                    restartOtherThan(lens)
                    startCamera(lens, onFirstFrame)
                }
            }
        }
    }

    /**
     * Phones promise that both cameras run only when both were open before one of them started. So
     * the running one starts anew once [lens] is open, for which its picture stands still a moment.
     *
     * shortcut: it stays open meanwhile, though Android wants it closed and opened too; do that if
     * a phone still refuses, as the picture then stands still for longer.
     */
    private fun restartOtherThan(lens: CameraLens) {
        val input = inputs[lens.other] ?: return
        val camera = cameras.getValue(lens.other)
        camera.restart(input.frames.surface, input.bufferSize) {
            // Rather one camera than none.
            closeCamera(lens)
            reportFailure(
                CameraFailedException("The cameras do not run together", isPhonesFault = true),
                lens,
            )
            reportFailure(lens.other) {
                camera.start(input.frames.surface, input.bufferSize, onRefused = null)
            }
        }
    }

    /** Tells those who wait for [waking] how it went. A camera that failed sleeps again. */
    private fun finishWaking(waking: Waking, outcome: Result<Unit>) {
        if (waking.isOver) return
        waking.isOver = true
        wakings.remove(waking.lens)
        if (outcome.isSuccess) awakeLenses += waking.lens
        noteInHistory(outcome)
        if (outcome.isFailure) cameraHandler.post { closeCamera(waking.lens) }
        waking.onDone.forEach { it(outcome) }
    }

    private fun putToSleep(lens: CameraLens, onAsleep: (Result<Unit>) -> Unit) {
        wakings[lens]?.let {
            val error = IllegalStateException("The camera went back to sleep")
            finishWaking(it, Result.failure(error))
        }
        awakeLenses -= lens
        cameraHandler.post {
            closeCamera(lens) { mainHandler.post { onAsleep(Result.success(Unit)) } }
        }
    }

    private fun closeCamera(lens: CameraLens, onClosed: () -> Unit = {}) {
        // Closing takes a while, in which a clip already goes on without this camera.
        renderer.runOnDrawingThread { renderer.stopDrawing(lens) }
        cameras.getValue(lens).close {
            val input = inputs.remove(lens)
            if (input != null) renderer.runOnDrawingThread { renderer.closeInput(lens, input) }
            onClosed()
        }
    }

    fun setLayout(layout: LayoutMessage) {
        renderer.layout = DualCameraLayout(layout, config.resolution)
    }

    fun setZoomRatio(lens: CameraLens, ratio: Float) = cameraOf(lens).setZoomRatio(ratio)

    fun setTorchEnabled(isEnabled: Boolean) =
        cameraOf(CameraLens.BACK).setTorchEnabled(isEnabled)

    /** Focuses [lens] on a point of its upright picture, given as fractions of its size. */
    fun setFocusPoint(lens: CameraLens, x: Float, y: Float) = cameraOf(lens).setFocusPoint(
        x, y, isMirrored = lens == CameraLens.FRONT && renderer.layout.mirrorFront,
    )

    /**
     * Saves the current picture, with [mirrorFront] in place of the layout's, and calls [onSaved]
     * with the file's path.
     */
    fun takePhoto(mirrorFront: Boolean, onSaved: (Result<String>) -> Unit) =
        renderer.takePhoto(mirrorFront) { photo ->
            runOnFileThread(onSaved) {
                val file = createFile("jpg")
                val isSaved = file.outputStream().use {
                    photo.getOrThrow().compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
                }
                if (!isSaved) {
                    file.delete()
                    throw IOException("The photo could not be saved")
                }
                file.path
            }
        }

    fun startRecording(onStarted: (Result<Unit>) -> Unit) = runOnFileThread(onStarted) {
        check(recorder == null) { "A recording is already running" }
        val recorder = DualCameraRecorder.start(
            context,
            createFile("mp4"),
            DualCameraRecorder.Settings(
                resolution = config.resolution,
                codec = config.codec,
                hasAudio = config.recordAudio,
                maxDurationMs = config.maxDurationMs.toInt(),
            ),
            object : DualCameraRecorder.Listener {
                // The recorder takes no more frames, so drawing them would get stuck.
                override fun onMaxDurationReached() = runOnFileThread(
                    onDone = { listener.onMaxDurationReached() },
                    block = renderer::stopRecording,
                )

                override fun onError(message: String) = runOnFileThread(
                    onDone = { listener.onError("recording_failed", message) },
                    block = renderer::stopRecording,
                )
            },
        )
        try {
            renderer.startRecording(
                recorder.surface,
                recorder.surfaceWidth,
                recorder.surfaceHeight,
            )
        } catch (error: RuntimeException) {
            recorder.discard()
            throw error
        }
        this.recorder = recorder
    }

    /** Ends the clip and calls [onSaved] with the file's path. */
    fun stopRecording(onSaved: (Result<String>) -> Unit) = runOnFileThread(onSaved) {
        val recorder = checkNotNull(recorder) { "No recording is running" }
        this.recorder = null
        renderer.stopRecording()
        recorder.stop()
        recorder.file.path
    }

    /** Closes the cameras and calls [onClosed] once others can open them. */
    fun close(onClosed: () -> Unit) {
        isClosed = true
        val outcome = Result.failure<Unit>(IllegalStateException("The cameras were closed"))
        finishOpening(outcome)
        wakings.values.toList().forEach { finishWaking(it, outcome) }
        renderer.close()
        cameraHandler.post {
            if (cameras.isEmpty()) return@post finishClosing(onClosed)
            var openCount = cameras.size
            cameras.values.forEach { camera ->
                camera.close { if (--openCount == 0) finishClosing(onClosed) }
            }
        }
        fileExecutor.execute { recorder?.discard() }
        fileExecutor.shutdown()
    }

    private fun finishClosing(onClosed: () -> Unit) {
        val inputs = inputs.toMap()
        renderer.runOnDrawingThread {
            inputs.forEach { (lens, input) -> renderer.closeInput(lens, input) }
        }
        mainHandler.post(onClosed)
    }

    private fun cameraOf(lens: CameraLens): LensCamera =
        checkNotNull(cameras[lens].takeIf { lens in awakeLenses }) { "The cameras are closed" }

    private fun finishOpening(outcome: Result<Unit>) {
        mainHandler.removeCallbacks(openTimeout)
        val onOpened = onOpened ?: return
        this.onOpened = null
        noteInHistory(outcome)
        onOpened(outcome)
    }

    private fun noteInHistory(outcome: Result<Unit>) {
        val areBothOpen = awakeLenses.size == CameraLens.entries.size
        val error = outcome.exceptionOrNull()
        cameraHandler.post {
            if (error == null) {
                history.onOpened(areBothOpen)
            } else {
                history.onFailed((error as? CameraFailedException)?.isPhonesFault == true)
            }
        }
    }

    /**
     * Ends opening the cameras, or waking [lens], with [error], or reports it once they are open.
     * Leaves [lens] out when the error is not about one of them.
     */
    private fun fail(code: String, error: Exception, lens: CameraLens?) {
        if (isClosed) return
        wakings[lens]?.let { return finishWaking(it, Result.failure(error)) }
        // It fell asleep in the meantime.
        if (lens != null && lens !in awakeLenses) return
        if (onOpened == null) return listener.onError(code, error.message ?: code)
        finishOpening(Result.failure(error))
    }

    private fun <T> runOnFileThread(onDone: (Result<T>) -> Unit, block: () -> T) {
        val work = Runnable {
            val outcome = runCatching(block)
            mainHandler.post { onDone(outcome) }
        }
        try {
            fileExecutor.execute(work)
        } catch (error: RejectedExecutionException) {
            mainHandler.post { onDone(Result.failure(error)) }
        }
    }

    private fun createFile(extension: String): File =
        File.createTempFile("dual_camera_", ".$extension", context.cacheDir)

    companion object {
        private const val OPEN_TIMEOUT_MS = 5_000L
        private const val JPEG_QUALITY = 95

        /** Whether the phone can open its front and back camera together right now. */
        fun capabilitiesOf(context: Context): CameraCapabilities {
            val manager = context.getSystemService(CameraManager::class.java)
            val reason = when {
                !isUpright(context) -> UnsupportedReason.UNSUPPORTED_ORIENTATION
                findCameras(context, manager) == null -> UnsupportedReason.NO_CONCURRENT_CAMERA
                else -> null
            }
            return CameraCapabilities(isSupported = reason == null, reason = reason)
        }

        /**
         * shortcut: only while the screen is in its natural orientation, where the pictures come
         * upright; support others when an app needs clips on their side.
         */
        private fun isUpright(context: Context): Boolean =
            context.getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY).rotation == Surface.ROTATION_0

        /** The ids of the front and the back camera to open together, or null. */
        private fun findCameras(context: Context, manager: CameraManager): Map<CameraLens, String>? {
            if (!isUpright(context) || OpeningHistory(context).isHopeless) return null
            // In the phone's order, where its main cameras come first.
            val cameras = manager.cameraIdList
                .associateWith(manager::getCameraCharacteristics)
                .filterValues(LensCamera::isMountedSideways)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val promised = manager.concurrentCameraIds
                    .mapNotNull { ids -> pairOf(cameras.filterKeys { it in ids }) }
                    .minByOrNull { cameras.keys.indexOf(it.getValue(CameraLens.BACK)) }
                if (promised != null) return promised
            }
            // Many phones run two good cameras without their maker promising it.
            return pairOf(cameras.filterValues(LensCamera::isCapable))
        }

        private fun pairOf(cameras: Map<String, CameraCharacteristics>): Map<CameraLens, String>? {
            fun first(facing: Int): String? = cameras.entries
                .firstOrNull { it.value[CameraCharacteristics.LENS_FACING] == facing }?.key
            return mapOf(
                CameraLens.BACK to (first(CameraCharacteristics.LENS_FACING_BACK) ?: return null),
                CameraLens.FRONT to (first(CameraCharacteristics.LENS_FACING_FRONT) ?: return null),
            )
        }
    }
}
