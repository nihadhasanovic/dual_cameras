package com.romanslack.dual_cameras_android

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ConcurrentCamera.SingleCameraConfig
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import io.flutter.view.TextureRegistry
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The front and the back camera, open at the same time. Used on the main thread, where the
 * callbacks are called too.
 */
internal class DualCameraSession(
    val id: Long,
    private val activity: Activity,
    private val lifecycleOwner: LifecycleOwner,
    private val provider: ProcessCameraProvider,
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
    private var cameras: Map<CameraLens, Camera> = emptyMap()
    private val stateObserver = Observer<CameraState> { state ->
        state.error?.let { fail("camera_error", CameraFailedException(it)) }
    }
    private var onOpened: ((Result<Unit>) -> Unit)? = null
    private val openTimeout = Runnable {
        finishOpening(Result.failure(IllegalStateException("The cameras did not start")))
    }
    private var isClosed = false

    /** Only used on [fileExecutor]. */
    private var recorder: DualCameraRecorder? = null

    /** What the open [lens] can do. */
    fun infoOf(lens: CameraLens): LensInfo {
        val cameraInfo = cameras.getValue(lens).cameraInfo
        val zoomState = cameraInfo.zoomState.value
        return LensInfo(
            textureId = renderer.textureIds.getValue(lens),
            minZoom = (zoomState?.minZoomRatio ?: 1f).toDouble(),
            maxZoom = (zoomState?.maxZoomRatio ?: 1f).toDouble(),
            hasTorch = cameraInfo.hasFlashUnit(),
        )
    }

    /** Opens both cameras and calls [onOpened] once both deliver frames, or with what failed. */
    fun open(onOpened: (Result<Unit>) -> Unit) {
        this.onOpened = onOpened
        mainHandler.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
        try {
            val cameraInfos = checkNotNull(findConcurrentCameras(activity, provider)) {
                "The phone cannot open both cameras"
            }
            // CameraX refuses a second camera while one is bound on its own.
            provider.unbindAll()
            cameras = provider.bindToLifecycle(
                cameraInfos.map { (lens, cameraInfo) ->
                    val preview = createPreview().also { renderer.attach(lens, it) }
                    SingleCameraConfig(
                        cameraInfo.cameraSelector,
                        UseCaseGroup.Builder().addUseCase(preview).build(),
                        lifecycleOwner,
                    )
                },
            ).cameras.associateBy { checkNotNull(lensOf(it.cameraInfo)) }
            cameras.values.forEach { it.cameraInfo.cameraState.observeForever(stateObserver) }
        } catch (error: Exception) {
            finishOpening(Result.failure(error))
        }
    }

    fun setLayout(layout: LayoutMessage) {
        renderer.layout = DualCameraLayout(layout, config.resolution)
    }

    fun setZoomRatio(lens: CameraLens, ratio: Float) {
        val camera = cameraOf(lens)
        val limits = camera.cameraInfo.zoomState.value
        camera.cameraControl.setZoomRatio(
            if (limits == null) ratio else ratio.coerceIn(limits.minZoomRatio, limits.maxZoomRatio),
        )
    }

    fun setTorchEnabled(isEnabled: Boolean) {
        val camera = cameraOf(CameraLens.BACK)
        check(camera.cameraInfo.hasFlashUnit()) { "The phone has no torch" }
        camera.cameraControl.enableTorch(isEnabled)
    }

    /** Focuses [lens] on a point of its upright picture, given as fractions of its size. */
    fun setFocusPoint(lens: CameraLens, x: Float, y: Float) {
        val camera = cameraOf(lens)
        val point = DisplayOrientedMeteringPointFactory(
            ContextCompat.getDisplayOrDefault(activity),
            camera.cameraInfo,
            1f,
            1f,
        ).createPoint(x, y)
        val action = FocusMeteringAction.Builder(point).build()
        check(camera.cameraInfo.isFocusMeteringSupported(action)) { "The lens cannot focus" }
        camera.cameraControl.startFocusAndMetering(action)
    }

    /** Saves the current picture and calls [onSaved] with the file's path. */
    fun takePhoto(onSaved: (Result<String>) -> Unit) = renderer.takePhoto { photo ->
        runOnFileThread(onSaved) {
            val file = createFile("jpg")
            file.outputStream().use {
                photo.getOrThrow().compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
            }
            file.path
        }
    }

    fun startRecording(onStarted: (Result<Unit>) -> Unit) = runOnFileThread(onStarted) {
        check(recorder == null) { "A recording is already running" }
        val recorder = DualCameraRecorder.start(
            activity,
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

                override fun onError(message: String) =
                    listener.onError("recording_failed", message)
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

    fun close() {
        if (isClosed) return
        isClosed = true
        finishOpening(Result.failure(IllegalStateException("The cameras were closed")))
        cameras.values.forEach { it.cameraInfo.cameraState.removeObserver(stateObserver) }
        provider.unbindAll()
        renderer.close()
        fileExecutor.execute { recorder?.discard() }
        fileExecutor.shutdown()
    }

    private fun cameraOf(lens: CameraLens): Camera =
        checkNotNull(cameras[lens]) { "The cameras are closed" }

    private fun finishOpening(outcome: Result<Unit>) {
        mainHandler.removeCallbacks(openTimeout)
        val onOpened = onOpened ?: return
        this.onOpened = null
        onOpened(outcome)
    }

    /**
     * Ends opening the cameras with [error], or reports it once they are open. CameraX may still
     * get over a camera that is only in use elsewhere, so opening goes on until the timeout then.
     */
    private fun fail(code: String, error: Exception) {
        when {
            isClosed -> return
            onOpened == null -> listener.onError(code, error.message ?: code)
            error is CameraFailedException && error.isRecoverable -> return
            else -> finishOpening(Result.failure(error))
        }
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
        File.createTempFile("dual_camera_", ".$extension", activity.cacheDir)

    private fun createPreview(): Preview = Preview.Builder()
        .setTargetRotation(Surface.ROTATION_0)
        .setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        // Cameras count their sizes lying on the side.
                        Size(config.resolution.height, config.resolution.width),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build(),
        )
        .build()

    /** What CameraX says is wrong with a camera. */
    private class CameraFailedException(error: CameraState.StateError) :
        Exception("The camera failed: ${describe(error.code)}", error.cause) {
        val isRecoverable = error.type == CameraState.ErrorType.RECOVERABLE

        private companion object {
            fun describe(code: Int): String = when (code) {
                CameraState.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras are in use"
                CameraState.ERROR_CAMERA_IN_USE -> "another app uses it"
                CameraState.ERROR_CAMERA_DISABLED -> "the device's policy forbids it"
                CameraState.ERROR_CAMERA_FATAL_ERROR -> "it stopped working"
                CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "do not disturb is on"
                else -> "error $code"
            }
        }
    }

    companion object {
        private const val OPEN_TIMEOUT_MS = 5_000L
        private const val JPEG_QUALITY = 95

        /** Whether the phone can open its front and back camera together right now. */
        fun capabilitiesOf(context: Context, provider: ProcessCameraProvider): CameraCapabilities {
            val reason = when {
                !isUpright(context) -> UnsupportedReason.UNSUPPORTED_ORIENTATION
                findConcurrentCameras(context, provider) == null ->
                    UnsupportedReason.NO_CONCURRENT_CAMERA
                else -> null
            }
            return CameraCapabilities(isSupported = reason == null, reason = reason)
        }

        /**
         * shortcut: only while the screen is in its natural orientation, where the pictures come
         * upright; support others when an app needs clips on their side.
         */
        private fun isUpright(context: Context): Boolean =
            ContextCompat.getDisplayOrDefault(context).rotation == Surface.ROTATION_0

        /** The front and back camera the phone's maker allows to be open together, or null. */
        private fun findConcurrentCameras(
            context: Context,
            provider: ProcessCameraProvider,
        ): Map<CameraLens, CameraInfo>? {
            val isSupported =
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
            if (!isSupported || !isUpright(context)) return null
            for (combination in provider.availableConcurrentCameraInfos) {
                val back = combination.firstOrNull { lensOf(it) == CameraLens.BACK }
                val front = combination.firstOrNull { lensOf(it) == CameraLens.FRONT }
                if (back != null && front != null) {
                    return mapOf(CameraLens.BACK to back, CameraLens.FRONT to front)
                }
            }
            return null
        }

        private fun lensOf(cameraInfo: CameraInfo): CameraLens? = when (cameraInfo.lensFacing) {
            CameraSelector.LENS_FACING_BACK -> CameraLens.BACK
            CameraSelector.LENS_FACING_FRONT -> CameraLens.FRONT
            else -> null
        }
    }
}
