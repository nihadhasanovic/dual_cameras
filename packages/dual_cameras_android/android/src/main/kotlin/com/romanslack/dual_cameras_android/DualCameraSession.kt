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
 * The front and the back camera, open at the same time. Used on the main thread, where the
 * callbacks are called too. The cameras take a while to open and close, so that happens on the
 * thread of [cameraHandler], which all sessions share to follow one another.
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
            override fun onStarted() = finishOpening(Result.success(Unit))
            override fun onFailed(error: Exception) = fail("drawing_failed", error)
            override fun onStats(stats: FrameStats) = listener.onStats(stats)
        },
    )

    /** Set on the thread of [cameraHandler], once before the cameras open. */
    @Volatile
    private var cameras: Map<CameraLens, LensCamera> = emptyMap()

    // The next two are only used on the thread of [cameraHandler].
    private val inputs = mutableMapOf<CameraLens, DualCameraRenderer.CameraInput>()
    private val history by lazy { OpeningHistory(context) }
    private var onOpened: ((Result<Unit>) -> Unit)? = null
    private val openTimeout = Runnable {
        fail("camera_error", CameraFailedException("The cameras did not start", isPhonesFault = true))
    }

    /** Only written on the main thread. */
    @Volatile
    private var isClosed = false

    /** Only used on [fileExecutor]. */
    private var recorder: DualCameraRecorder? = null

    /** What the open [lens] can do. */
    fun infoOf(lens: CameraLens): LensInfo {
        val camera = cameras.getValue(lens)
        return LensInfo(
            textureId = renderer.textureIds.getValue(lens),
            minZoom = camera.zoomRange.lower.toDouble(),
            maxZoom = camera.zoomRange.upper.toDouble(),
            hasTorch = camera.hasTorch,
        )
    }

    /** Opens both cameras and calls [onOpened] once both deliver frames, or with what failed. */
    fun open(onOpened: (Result<Unit>) -> Unit) {
        this.onOpened = onOpened
        cameraHandler.post { if (!isClosed) reportFailure(::openCameras) }
    }

    private fun openCameras() {
        val manager = context.getSystemService(CameraManager::class.java)
        val ids = checkNotNull(findCameras(context, manager)) {
            "The phone cannot open both cameras"
        }
        val cameras = ids.mapValues { (_, id) ->
            LensCamera(manager, id, cameraHandler, ::reportFailure)
        }
        this.cameras = cameras
        history.onOpening()
        // Counts from here, as the cameras of the session before may take a while to close.
        mainHandler.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
        var openCount = 0
        cameras.values.forEach { camera ->
            // Phones want both cameras open before the first one starts.
            camera.open { if (++openCount == cameras.size) reportFailure(::startCameras) }
        }
    }

    private fun startCameras() {
        cameras.forEach { (lens, camera) ->
            val size = camera.frameSizeFor(config.resolution)
            val canUseVideoFrames = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                history.canUseVideoFrames
            camera.start(
                openInput(lens, size, camera.sensorOrientation.takeIf { canUseVideoFrames }),
                size,
                openOtherSurface = {
                    history.onVideoFramesRefused()
                    openInput(lens, size)
                }.takeIf { canUseVideoFrames },
            )
        }
    }

    /** Returns the surface for the frames of [lens]. */
    private fun openInput(
        lens: CameraLens,
        size: Size,
        videoSensorOrientation: Int? = null,
    ): Surface {
        renderer.runOnDrawingThread {
            inputs.remove(lens)?.let { renderer.closeInput(lens, it) }
            inputs[lens] = renderer.openInput(lens, size, videoSensorOrientation)
        }
        return checkNotNull(inputs[lens]) { "Drawing is stuck" }.frames.surface
    }

    private fun reportFailure(block: () -> Unit) {
        try {
            block()
        } catch (error: Exception) {
            reportFailure(error)
        }
    }

    private fun reportFailure(error: Exception) {
        mainHandler.post { fail("camera_error", error) }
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

    /** Saves the current picture and calls [onSaved] with the file's path. */
    fun takePhoto(onSaved: (Result<String>) -> Unit) = renderer.takePhoto { photo ->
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
        finishOpening(Result.failure(IllegalStateException("The cameras were closed")))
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
        checkNotNull(cameras[lens]) { "The cameras are closed" }

    private fun finishOpening(outcome: Result<Unit>) {
        mainHandler.removeCallbacks(openTimeout)
        val onOpened = onOpened ?: return
        this.onOpened = null
        val error = outcome.exceptionOrNull()
        cameraHandler.post {
            if (error == null) {
                history.onOpened()
            } else {
                history.onFailed((error as? CameraFailedException)?.isPhonesFault == true)
            }
        }
        onOpened(outcome)
    }

    /** Ends opening the cameras with [error], or reports it once they are open. */
    private fun fail(code: String, error: Exception) {
        if (isClosed) return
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
