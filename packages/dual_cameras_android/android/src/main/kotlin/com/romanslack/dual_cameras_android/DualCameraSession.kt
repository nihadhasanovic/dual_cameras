package com.romanslack.dual_cameras_android

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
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
 * happens on the thread of [cameraLooper], which all sessions share to follow one another.
 */
internal class DualCameraSession(
    val id: Long,
    private val context: Context,
    cameraLooper: Looper,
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

    /** Android's own camera code runs here too, and throws on some phones. */
    private val cameraHandler = object : Handler(cameraLooper) {
        override fun dispatchMessage(message: Message) = try {
            super.dispatchMessage(message)
        } catch (error: RuntimeException) {
            // Would end the app otherwise.
            Log.e(TAG, "The cameras failed", error)
            reportFailure(error, lens = null)
        }
    }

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

    /** Whether the phone is known to run both. Only written on the thread of [cameraHandler]. */
    @Volatile
    private var haveBothRun = false

    // The next three are only used on the thread of [cameraHandler].

    /** The running camera [reopenBoth] closed, until it starts again. */
    private var pausedLens: CameraLens? = null
    private val inputs = mutableMapOf<CameraLens, DualCameraRenderer.CameraInput>()
    private val history by lazy { OpeningHistory.of(context) }
    private var onOpened: ((Result<Unit>) -> Unit)? = null
    private val openTimeout = Runnable {
        fail(
            "camera_error",
            CameraFailedException("The cameras did not start", Fault.PHONE),
            lens = null,
        )
    }

    /**
     * Ends the time in which a failure still shows that the phone cannot run both cameras. Null
     * while they do not run together, or have for long enough. Only used on the main thread.
     */
    private var steadyTimer: Runnable? = null

    /** Only written on the main thread. */
    @Volatile
    private var isClosed = false

    /** Only used on [fileExecutor]. */
    private var recorder: DualCameraRecorder? = null

    /** A camera between its sleep and its first frame. */
    private class Waking(val lens: CameraLens) {
        val onDone = mutableListOf<(Result<Unit>) -> Unit>()

        /** Whether the phone was asked to open the camera. */
        @Volatile
        var hasStarted = false

        /** Whether both cameras were opened anew for it. Only used on the cameras' thread. */
        var hasReopened = false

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
        // In case the thread of the cameras is stuck in one of the session before.
        mainHandler.postDelayed(openTimeout, CLOSE_TIMEOUT_MS + OPEN_TIMEOUT_MS)
        cameraHandler.post { if (!isClosed) reportFailure { openCameras() } }
    }

    private fun openCameras() {
        val manager = context.getSystemService(CameraManager::class.java)
        val pair = checkNotNull(findCameras(context, manager)) {
            "The phone cannot open both cameras"
        }
        cameras = pair.mapValues { (lens, id) -> createCamera(manager, lens, id) }
        haveBothRun = history.haveBothRun
        history.onTrying()
        // Counts from here, as the cameras of the session before may take a while to close.
        mainHandler.removeCallbacks(openTimeout)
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

    private fun createCamera(
        manager: CameraManager,
        lens: CameraLens,
        id: String,
        settings: LensCamera.Settings = LensCamera.Settings(),
    ) = LensCamera(manager, id, cameraHandler, settings) { reportFailure(it, lens) }

    /** Returns a new camera of [lens] in place of its closed one. */
    private fun renewCamera(
        lens: CameraLens,
        settings: LensCamera.Settings = LensCamera.Settings(),
    ): LensCamera {
        val manager = context.getSystemService(CameraManager::class.java)
        val camera = createCamera(manager, lens, cameras.getValue(lens).cameraId, settings)
        cameras = cameras + (lens to camera)
        return camera
    }

    private fun startCameras(lenses: Set<CameraLens>) {
        var startedCount = 0
        val onFirstFrame = {
            if (++startedCount == lenses.size) {
                if (lenses.size == 1) {
                    finishOpening(Result.success(Unit))
                } else {
                    waitForBoth { finishOpening(Result.success(Unit)) }
                }
            }
        }
        lenses.forEach { startCamera(it, onFirstFrame) }
    }

    /**
     * Calls [onDelivered] once both cameras deliver, as the first may stand still without a word
     * when the second one starts. A phone that never ran both has to do so for a while.
     */
    private fun waitForBoth(onDelivered: () -> Unit) = renderer.waitForBoth(
        if (haveBothRun) 1 else TRIAL_FRAME_COUNT,
        onDelivered,
    )

    /**
     * Starts the open camera of [lens], for pictures of the size [resolution], which calls
     * [onFirstFrame] on the main thread. When the phone refuses that, calls [onRefused]. Without
     * it, the camera fails.
     */
    private fun startCamera(
        lens: CameraLens,
        onFirstFrame: () -> Unit,
        resolution: DualResolution = config.resolution,
        onRefused: (() -> Unit)? = null,
    ) {
        val camera = cameras.getValue(lens)
        val size = camera.frameSizeFor(resolution)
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
        mainHandler.postDelayed({ giveUp(waking) }, OPEN_TIMEOUT_MS)
        cameraHandler.post { openCamera(waking) }
    }

    private fun giveUp(waking: Waking) {
        if (waking.isOver) return
        reportIfStill(waking.lens.other)
        // It may still wait for the camera to close, which takes seconds in the dark.
        val fault = if (waking.hasStarted) Fault.PHONE else Fault.NOBODY
        val error = CameraFailedException("The camera did not start", fault)
        finishWaking(waking, Result.failure(error))
    }

    /** Some phones let a running camera stand still, without a word, when the other one starts. */
    private fun reportIfStill(lens: CameraLens) {
        if (lens !in awakeLenses || !renderer.isStandingStill(lens)) return
        fail("camera_error", CameraFailedException("The camera stands still", Fault.PHONE), lens)
    }

    private fun openCamera(waking: Waking) {
        val lens = waking.lens
        // It may still be falling asleep.
        cameras.getValue(lens).close {
            if (waking.isOver) return@close
            reportFailure(lens) {
                check(!history.isHopeless) { "The phone cannot open both cameras" }
                val camera = renewCamera(lens)
                history.onTrying()
                waking.hasStarted = true
                camera.open(onRefused = { reopenBoth(waking) }) {
                    reportFailure(lens) { startNextToOther(waking) }
                }
            }
        }
    }

    private fun startNextToOther(waking: Waking) {
        val lens = waking.lens
        val onFirstFrame = {
            waitForBoth { finishWaking(waking, Result.success(Unit)) }
            mainHandler.postDelayed({ giveUp(waking) }, TRIAL_TIMEOUT_MS)
            Unit
        }
        fun unlessOver(block: () -> Unit) = { if (!waking.isOver) reportFailure(lens, block) }
        startCamera(
            lens,
            onFirstFrame,
            onRefused = unlessOver {
                if (waking.hasReopened) {
                    // A smaller picture may still fit next to the other one.
                    val smaller = minOf(config.resolution, DualResolution.HD720)
                    startCamera(lens, onFirstFrame, smaller)
                } else {
                    restartOther(waking)
                    startCamera(lens, onFirstFrame, onRefused = { reopenBoth(waking) })
                }
            },
        )
    }

    /**
     * Phones promise that both cameras run only when both were open before one of them started. So
     * the running one starts anew now that both are, for which its picture stands still a moment.
     */
    private fun restartOther(waking: Waking) {
        val lens = waking.lens.other
        val input = inputs[lens] ?: return
        cameras.getValue(lens).restart(input.frames.surface, input.bufferSize) {
            reopenBoth(waking)
        }
    }

    /**
     * Closes both cameras and opens them again before either starts, which some phones insist on.
     * The front one goes first, as others refuse to open it last. The picture of the running camera
     * stands still for longer than with [restartOther].
     */
    private fun reopenBoth(waking: Waking) {
        if (waking.isOver) return
        waking.hasReopened = true
        val lens = waking.lens
        val running = cameras.getValue(lens.other)
        pausedLens = lens.other
        cameras.getValue(lens).close()
        running.close {
            if (waking.isOver) return@close
            renewCamera(lens)
            renewCamera(lens.other, running.settings)
            openReopened(CameraLens.FRONT, waking) {
                openReopened(CameraLens.BACK, waking) {
                    startPaused(lens.other, onRefused = {
                        pausedLens = lens.other
                        keepOther(waking)
                    })
                    // Its pictures go on sooner when the other one starts in the next turn.
                    cameraHandler.post {
                        if (!waking.isOver) reportFailure(lens) { startNextToOther(waking) }
                    }
                }
            }
        }
    }

    private fun openReopened(lens: CameraLens, waking: Waking, onOpened: () -> Unit) =
        reportFailure(lens) {
            cameras.getValue(lens).open(onRefused = { keepOther(waking) }, onOpened)
        }

    /** Goes back to the camera that ran before the [waking]. Rather one camera than none. */
    private fun keepOther(waking: Waking) {
        closeCamera(waking.lens)
        reportFailure(
            CameraFailedException("The cameras do not run together", Fault.PHONE),
            waking.lens,
        )
    }

    /** Runs the camera of [lens] alone again if [reopenBoth] closed it. */
    private fun resume(lens: CameraLens) {
        if (lens != pausedLens) return
        val camera = cameras.getValue(lens)
        if (camera.isOpen) return startPaused(lens)
        pausedLens = null
        camera.close {
            if (isClosed) return@close
            reportFailure(lens) {
                renewCamera(lens, camera.settings).open { startPaused(lens) }
            }
        }
    }

    /** Starts the open camera of [lens] with the frames it had before [reopenBoth]. */
    private fun startPaused(lens: CameraLens, onRefused: (() -> Unit)? = null) {
        pausedLens = null
        val input = inputs[lens] ?: return
        reportFailure(lens) {
            cameras.getValue(lens).start(input.frames.surface, input.bufferSize, onRefused)
        }
    }

    /** Tells those who wait for [waking] how it went. A camera that failed sleeps again. */
    private fun finishWaking(waking: Waking, outcome: Result<Unit>) {
        if (waking.isOver) return
        waking.isOver = true
        wakings.remove(waking.lens)
        if (outcome.isSuccess) awakeLenses += waking.lens
        noteOutcome(outcome, isNextToOther = true)
        if (outcome.isFailure) {
            cameraHandler.post { closeCamera(waking.lens) }
            mainHandler.postDelayed({ reportIfStill(waking.lens.other) }, TRIAL_TIMEOUT_MS)
        }
        waking.onDone.forEach { it(outcome) }
    }

    private fun putToSleep(lens: CameraLens, onAsleep: (Result<Unit>) -> Unit) {
        wakings[lens]?.let {
            val error = CameraFailedException("The camera went back to sleep", Fault.NOBODY)
            finishWaking(it, Result.failure(error))
        }
        awakeLenses -= lens
        endTry()
        cameraHandler.post {
            closeCamera(lens) { mainHandler.post { onAsleep(Result.success(Unit)) } }
        }
    }

    private fun closeCamera(lens: CameraLens, onClosed: () -> Unit = {}) {
        // Closing takes a while, in which a clip already goes on without this camera.
        renderer.runOnDrawingThread { renderer.stopDrawing(lens) }
        if (lens == pausedLens) pausedLens = null
        cameras.getValue(lens).close {
            val input = inputs.remove(lens)
            if (input != null) renderer.runOnDrawingThread { renderer.closeInput(lens, input) }
            onClosed()
            resume(lens.other)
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
        val outcome = Result.failure<Unit>(
            CameraFailedException("The cameras were closed", Fault.NOBODY),
        )
        finishOpening(outcome)
        wakings.values.toList().forEach { finishWaking(it, outcome) }
        endTry()
        renderer.close()
        val onClosedInTime = mainHandler.callOnceWithin(CLOSE_TIMEOUT_MS, Unit) { onClosed() }
        cameraHandler.post {
            if (cameras.isEmpty()) return@post finishClosing(onClosedInTime)
            var openCount = cameras.size
            cameras.values.forEach { camera ->
                camera.close { if (--openCount == 0) finishClosing(onClosedInTime) }
            }
        }
        fileExecutor.execute { runCatching { recorder?.discard() } }
        fileExecutor.shutdown()
    }

    private fun finishClosing(onClosed: (Unit) -> Unit) {
        val inputs = inputs.toMap()
        renderer.runOnDrawingThread {
            inputs.forEach { (lens, input) -> renderer.closeInput(lens, input) }
        }
        onClosed(Unit)
    }

    private fun cameraOf(lens: CameraLens): LensCamera =
        checkNotNull(cameras[lens].takeIf { lens in awakeLenses }) { "The cameras are closed" }

    private fun finishOpening(outcome: Result<Unit>) {
        mainHandler.removeCallbacks(openTimeout)
        val onOpened = onOpened ?: return
        this.onOpened = null
        noteOutcome(outcome, isNextToOther = awakeLenses.size == CameraLens.entries.size)
        onOpened(outcome)
    }

    /** Remembers how opening the cameras, or waking one [isNextToOther], went. */
    private fun noteOutcome(outcome: Result<Unit>, isNextToOther: Boolean) {
        val error = outcome.exceptionOrNull()
        when {
            error != null -> noteFailure(error, isNextToOther)
            isNextToOther -> watchBoth()
            else -> cameraHandler.post { history.onTriedEnough() }
        }
    }

    private fun noteFailure(error: Throwable, isNextToOther: Boolean) {
        val isPhonesFault = when ((error as? CameraFailedException)?.fault) {
            Fault.NOBODY -> false
            Fault.PHONE_IF_BOTH_RUN -> isNextToOther
            // Drawing that fails, for one, throws other errors.
            Fault.PHONE, null -> true
        }
        cameraHandler.post { if (isPhonesFault) history.onFailed() else history.onTriedEnough() }
    }

    /** Some phones only break down a moment after both cameras started. */
    private fun watchBoth() {
        cameraHandler.post {
            haveBothRun = true
            history.onBothRun()
        }
        val timer = Runnable {
            steadyTimer = null
            cameraHandler.post { history.onBothSteady() }
        }
        steadyTimer = timer
        mainHandler.postDelayed(timer, STEADY_MS)
    }

    /** Returns whether both cameras ran together, for too short a time to be sure of them. */
    private fun endTry(): Boolean {
        val timer = steadyTimer ?: return false
        steadyTimer = null
        mainHandler.removeCallbacks(timer)
        cameraHandler.post { history.onTriedEnough() }
        return true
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
        if (onOpened != null) return finishOpening(Result.failure(error))
        if (endTry()) noteFailure(error, isNextToOther = true)
        val waking = wakings.values.firstOrNull { it.hasStarted }
        if (waking != null) {
            // Some phones rather give up the camera that runs than refuse another one.
            cameraHandler.post { history.onRunningCameraLost() }
            val loss = CameraFailedException("The camera stopped the other one", Fault.NOBODY)
            finishWaking(waking, Result.failure(loss))
        }
        listener.onError(code, error.message ?: code)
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
        private const val TAG = "DualCameraSession"

        /** Phones that fold take more than five seconds at times. */
        private const val OPEN_TIMEOUT_MS = 8_000L

        /** In the dark, a camera that looks for its focus takes seconds to close. */
        private const val CLOSE_TIMEOUT_MS = 5_000L

        /** How long both cameras have to run until a failure no longer counts against the phone. */
        private const val STEADY_MS = 20_000L

        /**
         * What each of two cameras has to deliver before a phone that never ran both is known to:
         * a second of frames, for which it gets longer as cameras slow down in the dark.
         */
        private const val TRIAL_FRAME_COUNT = 30
        private const val TRIAL_TIMEOUT_MS = 2_500L
        private const val JPEG_QUALITY = 95

        /** Whether the phone can open its front and back camera together right now. */
        fun capabilitiesOf(context: Context): CameraCapabilities {
            val manager = context.getSystemService(CameraManager::class.java)
            val reason = when {
                !isUpright(context) -> UnsupportedReason.UNSUPPORTED_ORIENTATION
                findCameras(context, manager) == null -> UnsupportedReason.NO_CONCURRENT_CAMERA
                !OpeningHistory.of(context).haveBothRun -> UnsupportedReason.UNTESTED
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
            if (!isUpright(context) || OpeningHistory.of(context).isHopeless) return null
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
            // Many phones run both without their maker promising it, see [OpeningHistory]. Those
            // with little memory may lose the app over it.
            if (context.getSystemService(ActivityManager::class.java).isLowRamDevice) return null
            return pairOf(cameras.filterValues { !LensCamera.isLegacy(it) })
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
