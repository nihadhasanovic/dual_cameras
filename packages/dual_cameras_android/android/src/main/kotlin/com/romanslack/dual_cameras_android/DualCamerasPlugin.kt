package com.romanslack.dual_cameras_android

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.view.TextureRegistry

/**
 * Android implementation of dual_cameras: answers the calls from Dart and keeps the one
 * [DualCameraSession] that can be open.
 */
class DualCamerasPlugin : FlutterPlugin, ActivityAware, DualCameraHostApi {
    private lateinit var context: Context
    private lateinit var textures: TextureRegistry
    private lateinit var flutterApi: DualCameraFlutterApi
    private lateinit var cameraThread: HandlerThread
    private val mainHandler = Handler(Looper.getMainLooper())
    private var session: DualCameraSession? = null
    private var lastSessionId = 0L
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        textures = binding.textureRegistry
        flutterApi = DualCameraFlutterApi(binding.binaryMessenger)
        cameraThread = HandlerThread("dual-camera-lenses").apply { start() }
        DualCameraHostApi.setUp(binding.binaryMessenger, this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        // The thread has to see the cameras closed first.
        closeSession { cameraThread.quitSafely() }
        DualCameraHostApi.setUp(binding.binaryMessenger, null)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = Unit

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = Unit

    /** The cameras run as long as their activity. */
    override fun onDetachedFromActivity() = closeSession()

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun probeSupport(callback: (Result<CameraCapabilities>) -> Unit) {
        // The first look at the cameras can take a moment. It never ends once one of them is stuck.
        val stuck = CameraCapabilities(false, UnsupportedReason.NO_CONCURRENT_CAMERA)
        val answer =
            mainHandler.callOnceWithin(PROBE_TIMEOUT_MS, Result.success(stuck), callback)
        Handler(cameraThread.looper).post {
            answer(runCatching { DualCameraSession.capabilitiesOf(context) })
        }
    }

    override fun initialize(config: SessionConfig, callback: (Result<SessionInfo>) -> Unit) {
        closeSession()
        val id = ++lastSessionId
        val session = DualCameraSession(
            id, context, cameraThread.looper, textures, config, listenerOf(id),
        )
        this.session = session
        session.open { outcome ->
            val opened = outcome.mapCatching {
                SessionInfo(
                    id = id,
                    back = session.infoOf(CameraLens.BACK),
                    front = session.infoOf(CameraLens.FRONT),
                )
            }
            if (opened.isSuccess) {
                followThermalStatus(id)
                callback(opened)
            } else {
                closeSession(id) { callback(opened) }
            }
        }
    }

    override fun setAwake(
        sessionId: Long,
        lens: CameraLens,
        isAwake: Boolean,
        callback: (Result<Unit>) -> Unit,
    ) = withSession(sessionId, callback) { session ->
        session.setAwake(lens, isAwake) { outcome ->
            callback(
                outcome.recoverCatching { throw FlutterError("camera_error", it.message, null) },
            )
        }
    }

    override fun setLayout(
        sessionId: Long,
        layout: LayoutMessage,
        callback: (Result<Unit>) -> Unit,
    ) = callback(runCatching { sessionOf(sessionId).setLayout(layout) })

    override fun setZoom(
        sessionId: Long,
        lens: CameraLens,
        zoom: Double,
        callback: (Result<Unit>) -> Unit,
    ) = callback(runCatching { sessionOf(sessionId).setZoomRatio(lens, zoom.toFloat()) })

    override fun setFocusPoint(
        sessionId: Long,
        lens: CameraLens,
        x: Double,
        y: Double,
        callback: (Result<Unit>) -> Unit,
    ) = callback(
        runCatching { sessionOf(sessionId).setFocusPoint(lens, x.toFloat(), y.toFloat()) },
    )

    override fun setTorchEnabled(
        sessionId: Long,
        isEnabled: Boolean,
        callback: (Result<Unit>) -> Unit,
    ) = callback(runCatching { sessionOf(sessionId).setTorchEnabled(isEnabled) })

    override fun takePhoto(
        sessionId: Long,
        mirrorFront: Boolean,
        callback: (Result<String>) -> Unit,
    ) = withSession(sessionId, callback) { it.takePhoto(mirrorFront, callback) }

    override fun startRecording(sessionId: Long, callback: (Result<Unit>) -> Unit) =
        withSession(sessionId, callback) { it.startRecording(callback) }

    override fun stopRecording(sessionId: Long, callback: (Result<String>) -> Unit) =
        withSession(sessionId, callback) { session ->
            session.stopRecording { outcome ->
                val isEmpty = outcome.exceptionOrNull() is NothingRecordedException
                callback(
                    if (isEmpty) {
                        Result.failure(
                            FlutterError("nothing_recorded", "The clip has no frames", null),
                        )
                    } else {
                        outcome
                    },
                )
            }
        }

    override fun dispose(sessionId: Long, callback: (Result<Unit>) -> Unit) {
        closeSession(sessionId) { callback(Result.success(Unit)) }
    }

    private fun sessionOf(id: Long): DualCameraSession =
        checkNotNull(session?.takeIf { it.id == id }) { "The cameras are closed" }

    private fun <T> withSession(
        id: Long,
        callback: (Result<T>) -> Unit,
        block: (DualCameraSession) -> Unit,
    ) {
        val session = runCatching { sessionOf(id) }
            .getOrElse { return callback(Result.failure(it)) }
        block(session)
    }

    /** Closes the session, unless it is another one than [id], and calls [onClosed] then. */
    private fun closeSession(id: Long? = null, onClosed: () -> Unit = {}) {
        val session = session
        if (session == null || id != null && session.id != id) return onClosed()
        this.session = null
        unfollowThermalStatus()
        session.close(onClosed)
    }

    private fun listenerOf(sessionId: Long) = object : DualCameraSession.Listener {
        override fun onError(code: String, message: String) =
            flutterApi.onError(sessionId, code, message) {}

        override fun onMaxDurationReached() = flutterApi.onMaxDurationReached(sessionId) {}

        override fun onStats(stats: FrameStats) = flutterApi.onFrameStats(sessionId, stats) {}
    }

    /** Tells Dart how hot the phone is, now and on every change. */
    private fun followThermalStatus(sessionId: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            flutterApi.onThermal(sessionId, thermalLevelOf(status)) {}
        }
        // Some phones have no such service.
        runCatching {
            context.getSystemService(PowerManager::class.java)
                .addThermalStatusListener(context.mainExecutor, listener)
            thermalListener = listener
        }
    }

    private fun unfollowThermalStatus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener ?: return
        thermalListener = null
        runCatching {
            context.getSystemService(PowerManager::class.java).removeThermalStatusListener(listener)
        }
    }

    private fun thermalLevelOf(status: Int): ThermalLevel = when {
        status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
        status == PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SERIOUS
        status == PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.FAIR
        else -> ThermalLevel.NOMINAL
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 5_000L
    }
}

/**
 * Returns a function for any thread, whose first call runs [block] on this handler's thread. Runs
 * it with [late] when none came within [limitMs], as some phones never answer about their cameras.
 */
internal fun <T> Handler.callOnceWithin(limitMs: Long, late: T, block: (T) -> Unit): (T) -> Unit {
    var isDone = false
    fun finish(value: T) {
        if (isDone) return
        isDone = true
        block(value)
    }
    val timeout = Runnable { finish(late) }
    postDelayed(timeout, limitMs)
    return { value ->
        removeCallbacks(timeout)
        post { finish(value) }
    }
}
