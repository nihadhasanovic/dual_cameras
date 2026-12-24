package com.romanslack.dual_cameras_android

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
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
    private var activity: Activity? = null
    private var isAttached = false
    private var session: DualCameraSession? = null
    private var lastSessionId = 0L
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        textures = binding.textureRegistry
        flutterApi = DualCameraFlutterApi(binding.binaryMessenger)
        isAttached = true
        DualCameraHostApi.setUp(binding.binaryMessenger, this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        closeSession()
        isAttached = false
        DualCameraHostApi.setUp(binding.binaryMessenger, null)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        onAttachedToActivity(binding)

    /** The cameras run as long as their activity. */
    override fun onDetachedFromActivity() {
        closeSession()
        activity = null
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun probeSupport(callback: (Result<CameraCapabilities>) -> Unit) =
        withCameraProvider(callback) { provider ->
            val capabilities = DualCameraSession.capabilitiesOf(activity ?: context, provider)
            callback(Result.success(capabilities))
        }

    override fun initialize(config: SessionConfig, callback: (Result<SessionInfo>) -> Unit) =
        withCameraProvider(callback) { provider ->
            val activity = checkNotNull(activity) { "There is no activity to show the cameras in" }
            check(activity is LifecycleOwner) { "The activity has to be a LifecycleOwner" }
            closeSession()
            val id = ++lastSessionId
            val session = DualCameraSession(
                id, activity, activity, provider, textures, config, listenerOf(id),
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
                if (opened.isSuccess) followThermalStatus(id) else closeSession(id)
                callback(opened)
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

    override fun takePhoto(sessionId: Long, callback: (Result<String>) -> Unit) =
        withSession(sessionId, callback) { it.takePhoto(callback) }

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
        closeSession(sessionId)
        callback(Result.success(Unit))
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

    /** Closes the session, unless it is another one than [id]. */
    private fun closeSession(id: Long? = null) {
        val session = session ?: return
        if (id != null && session.id != id) return
        this.session = null
        unfollowThermalStatus()
        session.close()
    }

    private fun <T> withCameraProvider(
        callback: (Result<T>) -> Unit,
        block: (ProcessCameraProvider) -> Unit,
    ) {
        val provider = ProcessCameraProvider.getInstance(context)
        provider.addListener(
            {
                if (!isAttached) return@addListener
                try {
                    block(provider.get())
                } catch (error: Exception) {
                    callback(Result.failure(error))
                }
            },
            ContextCompat.getMainExecutor(context),
        )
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
        context.getSystemService(PowerManager::class.java)
            .addThermalStatusListener(ContextCompat.getMainExecutor(context), listener)
        thermalListener = listener
    }

    private fun unfollowThermalStatus() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener ?: return
        context.getSystemService(PowerManager::class.java).removeThermalStatusListener(listener)
        thermalListener = null
    }

    private fun thermalLevelOf(status: Int): ThermalLevel = when {
        status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
        status == PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SERIOUS
        status == PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.FAIR
        else -> ThermalLevel.NOMINAL
    }
}
