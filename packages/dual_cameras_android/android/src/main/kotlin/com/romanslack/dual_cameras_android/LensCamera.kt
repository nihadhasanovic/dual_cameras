package com.romanslack.dual_cameras_android

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * One camera of the phone, which sends its frames to a surface. Works on the thread of [handler],
 * where the callbacks are called too; the calls that change a setting can come from any thread.
 */
internal class LensCamera(
    private val manager: CameraManager,
    val cameraId: String,
    private val handler: Handler,
    private val onFailed: (CameraFailedException) -> Unit,
) {
    private val characteristics = manager.getCameraCharacteristics(cameraId)
    val isFront: Boolean =
        characteristics[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT

    /** How far the sensor is turned from the upright phone, in degrees. */
    val sensorOrientation: Int =
        checkNotNull(characteristics[CameraCharacteristics.SENSOR_ORIENTATION])
    private val sensorArea: Rect =
        checkNotNull(characteristics[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE])

    /** Next to another camera, phones promise no wider picture and no closer one than this. */
    val zoomRange: Range<Float> = Range(
        1f,
        characteristics[CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f,
    )

    /** Phones before Android 11 zoom by cropping the sensor instead. */
    private val hasZoomRatio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        characteristics[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] != null
    val hasTorch: Boolean = characteristics[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true
    private val canFocus = regionCount(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0
    private val canMeter = regionCount(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0

    // Everything below is only used on the thread of [handler].
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var frameSize = Size(0, 0)
    private var zoomRatio = 1f
    private var isOpening = false
    private var isClosed = false
    private var onClosed: () -> Unit = {}
    private val resetFocus = Runnable(::focusContinuously)

    /** The size to ask frames in for a [picture]: the smallest widescreen one that fills it. */
    fun frameSizeFor(picture: DualResolution): Size {
        val sizes = checkNotNull(characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            .getOutputSizes(SurfaceTexture::class.java)
        // Cameras count their sizes lying on the side.
        return sizes
            .filter { it.width >= picture.height && it.height >= picture.width }
            .minWithOrNull(
                compareBy<Size> { abs(it.width.toFloat() / it.height - 16f / 9) > 0.02f }
                    .thenBy { it.width * it.height },
            )
            ?: sizes.maxBy { it.width * it.height }
    }

    /** Opens the camera, whose permission the app must have. */
    @SuppressLint("MissingPermission")
    fun open(onOpened: () -> Unit) {
        try {
            manager.openCamera(cameraId, deviceCallback(onOpened), handler)
            isOpening = true
        } catch (error: CameraAccessException) {
            throw CameraFailedException(
                "The camera failed: ${error.message}",
                isPhonesFault = error.reason == CameraAccessException.MAX_CAMERAS_IN_USE ||
                    error.reason == CameraAccessException.CAMERA_ERROR,
            )
        }
    }

    private fun deviceCallback(onOpened: () -> Unit) = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (isClosed) return closeLate(camera)
            isOpening = false
            device = camera
            onOpened()
        }

        override fun onDisconnected(camera: CameraDevice) {
            closeLate(camera)
            fail("another app uses it", isPhonesFault = false)
        }

        override fun onError(camera: CameraDevice, error: Int) {
            closeLate(camera)
            fail(
                when (error) {
                    ERROR_CAMERA_IN_USE -> "another app uses it"
                    ERROR_MAX_CAMERAS_IN_USE -> "too many cameras are in use"
                    ERROR_CAMERA_DISABLED -> "the device's policy forbids it"
                    else -> "it stopped working ($error)"
                },
                isPhonesFault = error != ERROR_CAMERA_IN_USE && error != ERROR_CAMERA_DISABLED,
            )
        }

        /** Also ends a [close] that came while the camera was still opening. */
        private fun closeLate(camera: CameraDevice) {
            camera.close()
            isOpening = false
            onClosed()
            onClosed = {}
        }
    }

    /**
     * Sends frames of [size] to [surface] until the camera closes. When the phone refuses that,
     * calls [onRefused], which can start the camera in another way. Without it, the camera fails.
     */
    @Suppress("DEPRECATION")
    fun start(surface: Surface, size: Size, onRefused: (() -> Unit)?) {
        val device = device ?: return
        frameSize = size
        val refuse: (String?) -> Unit = { reason ->
            if (onRefused == null) {
                fail("it cannot send its pictures ($reason)", isPhonesFault = true)
            } else if (!isClosed) {
                onRefused()
            }
        }
        try {
            device.createCaptureSession(
                listOf(surface), sessionCallback(device, surface, refuse), handler,
            )
        } catch (error: CameraAccessException) {
            // Some phones refuse the second camera here instead of in the callback.
            refuse(error.message)
        } catch (error: IllegalArgumentException) {
            refuse(error.message)
        }
    }

    /**
     * Does [start] anew for a running camera, which keeps its settings. Phones skip setting up a
     * surface the camera already has, so it gets another one in between.
     */
    @Suppress("DEPRECATION")
    fun restart(surface: Surface, size: Size, onRefused: () -> Unit) =
        ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 1).use { between ->
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) = Unit
                override fun onConfigureFailed(session: CameraCaptureSession) = Unit
            }
            ignoreClosing {
                device?.createCaptureSession(listOf(between.surface), callback, handler)
            }
            start(surface, size, onRefused)
        }

    private fun sessionCallback(
        device: CameraDevice,
        surface: Surface,
        onRefused: (String?) -> Unit,
    ) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            if (isClosed) return
            this@LensCamera.session = session
            ignoreClosing { request = request ?: createRequest(device, surface) }
            applySettings()
        }

        override fun onConfigureFailed(session: CameraCaptureSession) = onRefused(null)
    }

    private fun createRequest(device: CameraDevice, surface: Surface): CaptureRequest.Builder =
        device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            frameRateRange()?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

    fun setZoomRatio(ratio: Float) = change {
        zoomRatio = zoomRange.clamp(ratio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasZoomRatio) {
            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        } else {
            set(CaptureRequest.SCALER_CROP_REGION, shownSensorArea())
        }
    }

    fun setTorchEnabled(isEnabled: Boolean) {
        check(hasTorch) { "The phone has no torch" }
        change {
            set(
                CaptureRequest.FLASH_MODE,
                if (isEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
        }
    }

    /**
     * Focuses on a point of the upright picture, given as fractions of its size, and sets the
     * brightness by it. Goes back to the whole picture after a while. The front camera's picture
     * can be [isMirrored].
     */
    fun setFocusPoint(x: Float, y: Float, isMirrored: Boolean) {
        check(canFocus || canMeter) { "The lens cannot focus" }
        handler.removeCallbacks(resetFocus)
        change {
            val area = arrayOf(meteringAreaAround(x, y, isMirrored))
            if (canMeter) set(CaptureRequest.CONTROL_AE_REGIONS, area)
            if (canFocus) {
                set(CaptureRequest.CONTROL_AF_REGIONS, area)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            }
        }
        if (canFocus) handler.post { ignoreClosing(::triggerFocus) }
        handler.postDelayed(resetFocus, FOCUS_HOLD_MS)
    }

    /** Calls [onClosed] once the camera writes no more frames and others can open it. */
    fun close(onClosed: () -> Unit = {}) {
        isClosed = true
        handler.removeCallbacks(resetFocus)
        session = null
        request = null
        device?.close()
        device = null
        if (!isOpening) return onClosed()
        // A session can close while its camera is still falling asleep.
        val onClosedBefore = this.onClosed
        this.onClosed = {
            onClosedBefore()
            onClosed()
        }
    }

    private fun focusContinuously() = change {
        set(CaptureRequest.CONTROL_AE_REGIONS, null)
        if (canFocus) {
            set(CaptureRequest.CONTROL_AF_REGIONS, null)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
    }

    /** Changes the settings the following frames are taken with. */
    private fun change(block: CaptureRequest.Builder.() -> Unit) {
        handler.post {
            ignoreClosing { request?.block() }
            applySettings()
        }
    }

    private fun applySettings() {
        val request = request ?: return
        ignoreClosing { session?.setRepeatingRequest(request.build(), null, handler) }
    }

    /** The trigger belongs into a single frame, next to the repeating ones. */
    private fun triggerFocus() {
        val request = request ?: return
        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        val frame = request.build()
        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        session?.capture(frame, null, handler)
    }

    /** A camera that fails also refuses calls; [deviceCallback] tells about that. */
    private fun ignoreClosing(block: () -> Unit) {
        try {
            block()
        } catch (_: CameraAccessException) {
        } catch (_: IllegalStateException) {
        }
    }

    private fun fail(reason: String, isPhonesFault: Boolean) {
        if (isClosed) return
        close()
        onFailed(CameraFailedException("The camera failed: $reason", isPhonesFault))
    }

    private fun regionCount(key: CameraCharacteristics.Key<Int>): Int = characteristics[key] ?: 0

    /** A steady 30 frames per second. A camera free to slow down halves them in a dim room. */
    private fun frameRateRange(): Range<Int>? =
        characteristics[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
            ?.filter { it.upper == FRAME_RATE }
            ?.maxByOrNull { it.lower }

    /** The part of the sensor the frames come from. */
    private fun shownSensorArea(): Rect {
        // With a zoom ratio, the camera counts from what it shows.
        val zoom = if (hasZoomRatio) 1f else zoomRatio
        return sensorArea.centerPart(1 / zoom, 1 / zoom)
    }

    private fun meteringAreaAround(x: Float, y: Float, isMirrored: Boolean): MeteringRectangle {
        val shown = shownSensorArea()
        val crop = coverCrop(
            pictureAspectRatio = shown.width().toFloat() / shown.height(),
            frameAspectRatio = frameSize.width.toFloat() / frameSize.height,
        )
        val frame = shown.centerPart(crop.width, crop.height)
        val point = sensorPointOf(x, y, sensorOrientation, isMirrored)
        val size = (frame.height() * METERING_AREA_SIZE).toInt()
        return MeteringRectangle(
            (frame.left + (point.x * frame.width()).toInt() - size / 2)
                .coerceIn(frame.left, frame.right - size),
            (frame.top + (point.y * frame.height()).toInt() - size / 2)
                .coerceIn(frame.top, frame.bottom - size),
            size,
            size,
            MeteringRectangle.METERING_WEIGHT_MAX,
        )
    }

    private fun Rect.centerPart(widthShare: Float, heightShare: Float): Rect {
        val partWidth = (width() * widthShare).toInt()
        val partHeight = (height() * heightShare).toInt()
        val partLeft = left + (width() - partWidth) / 2
        val partTop = top + (height() - partHeight) / 2
        return Rect(partLeft, partTop, partLeft + partWidth, partTop + partHeight)
    }

    companion object {
        private const val FRAME_RATE = 30
        private const val FOCUS_HOLD_MS = 5_000L

        /** A part of the picture's shorter side. */
        private const val METERING_AREA_SIZE = 0.15f

        /** Whether the camera's picture stands upright when the phone does. Not so on some tablets. */
        fun isMountedSideways(characteristics: CameraCharacteristics): Boolean =
            characteristics[CameraCharacteristics.SENSOR_ORIENTATION] in setOf(90, 270)

        /** Whether the camera is a good one, which can be expected to run next to another. */
        fun isCapable(characteristics: CameraCharacteristics): Boolean =
            characteristics[CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL] in setOf(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3,
            )
    }
}

/** A camera that could not open or stopped. */
internal class CameraFailedException(
    message: String,
    /** Whether the phone may not be able to run this camera next to the other one. */
    val isPhonesFault: Boolean,
) : Exception(message)
