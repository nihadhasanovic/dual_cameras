package com.romanslack.dual_cameras_android

import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.abs

/** The upright size of a picture in this resolution. */
internal val DualResolution.width: Int
    get() = when (this) {
        DualResolution.SD480 -> 480
        DualResolution.HD720 -> 720
        DualResolution.HD1080 -> 1080
    }

internal val DualResolution.height: Int
    get() = when (this) {
        DualResolution.SD480 -> 854
        DualResolution.HD720 -> 1280
        DualResolution.HD1080 -> 1920
    }

internal val CameraLens.other: CameraLens
    get() = if (this == CameraLens.BACK) CameraLens.FRONT else CameraLens.BACK

/**
 * Where the two cameras sit in the picture: [secondaryRect] is drawn over [primaryRect]. All sizes
 * are in pixels of the picture.
 */
internal class DualCameraLayout(
    val primary: CameraLens,
    val primaryRect: RectF,
    val secondaryRect: RectF,
    val cornerRadius: Float,
    val borderWidth: Float,
    val borderColor: Int,
    val opacity: Float,
    val mirrorFront: Boolean,
) {
    constructor(message: LayoutMessage, picture: DualResolution) : this(
        primary = message.primary,
        primaryRect = message.primaryRect.scaledTo(picture),
        secondaryRect = message.secondaryRect.scaledTo(picture),
        cornerRadius = (message.cornerRadius * picture.width).toFloat(),
        borderWidth = (message.borderWidth * picture.width).toFloat(),
        borderColor = message.borderColor.toInt(),
        opacity = message.opacity.toFloat(),
        mirrorFront = message.mirrorFront,
    )
}

private fun RectMessage.scaledTo(picture: DualResolution) = RectF(
    (left * picture.width).toFloat(),
    (top * picture.height).toFloat(),
    (right * picture.width).toFloat(),
    (bottom * picture.height).toFloat(),
)

/** The shown part of a picture, as a fraction of its width and height. */
internal class Crop(val width: Float, val height: Float)

/** Crops a picture to fill a frame, keeping its center. Aspect ratios are width / height. */
internal fun coverCrop(pictureAspectRatio: Float, frameAspectRatio: Float): Crop =
    if (frameAspectRatio > pictureAspectRatio) {
        Crop(1f, pictureAspectRatio / frameAspectRatio)
    } else {
        Crop(frameAspectRatio / pictureAspectRatio, 1f)
    }

/** A point, as fractions of a width and a height. */
internal data class Point(val x: Float, val y: Float)

/**
 * Where a point of the upright picture lies on the sensor, which is turned by [sensorOrientation]
 * degrees. The picture of the front camera is [isMirrored].
 */
internal fun sensorPointOf(
    x: Float,
    y: Float,
    sensorOrientation: Int,
    isMirrored: Boolean,
): Point {
    val fromLeft = if (isMirrored) 1 - x else x
    return when (sensorOrientation) {
        90 -> Point(y, 1 - fromLeft)
        180 -> Point(1 - fromLeft, 1 - y)
        270 -> Point(1 - y, fromLeft)
        else -> Point(fromLeft, y)
    }
}

/**
 * Gives the frames of a clip increasing times on the clock the microphone uses,
 * [System.nanoTime]. Cameras stamp their frames with that clock or with the one that keeps
 * counting while the phone sleeps, and the two cameras' frames overlap when the clip moves from
 * one to the other.
 */
internal class FrameClock(
    private val nanoTime: () -> Long = System::nanoTime,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private var lastFrameTimeNs = 0L

    fun next(cameraTimestampNs: Long): Long {
        val now = nanoTime()
        val sleepOffsetNs = now - elapsedRealtimeNanos()
        val isSleepIncluded =
            abs(now - cameraTimestampNs) > abs(now - (cameraTimestampNs + sleepOffsetNs))
        val timeNs = if (isSleepIncluded) cameraTimestampNs + sleepOffsetNs else cameraTimestampNs
        lastFrameTimeNs = maxOf(timeNs, lastFrameTimeNs + MIN_FRAME_STEP_NS)
        return lastFrameTimeNs
    }

    private companion object {
        const val MIN_FRAME_STEP_NS = 1_000_000L
    }
}

/** Finds out whether both cameras deliver, each of them [frameCount] frames from now on. */
internal class BothCamerasCheck(frameCount: Int, val onPassed: () -> Unit) {
    private val missingFrames = CameraLens.entries.associateWithTo(mutableMapOf()) { frameCount }

    /** Counts a frame of [lens]; true once none is missing. */
    fun isPassedWith(lens: CameraLens): Boolean {
        missingFrames.computeIfPresent(lens) { _, count -> (count - 1).takeIf { it > 0 } }
        return missingFrames.isEmpty()
    }
}

/**
 * Picks the camera whose frames set the pace of a clip. It stays the same when the cameras swap,
 * as they do not take their frames at the same time, and a change of pace shows as a hitch. Only a
 * camera that falls behind, as some do in a dim room, hands over to the other one. One whose
 * frames come late and then all at once, as on some phones during a zoom, does not.
 */
internal class FramePacer {
    private var pace: CameraLens? = null

    /** How many frames the camera that sets the pace owes. */
    private var framesBehind = 0

    /** Whether the clip gets a frame now that [lens] has delivered one. */
    fun isDue(lens: CameraLens, primary: CameraLens): Boolean {
        val pace = pace ?: primary
        this.pace = pace
        if (lens == pace) {
            if (framesBehind > 0) framesBehind--
            return true
        }
        if (++framesBehind < MAX_FRAMES_BEHIND) return false
        this.pace = lens
        framesBehind = 0
        return true
    }

    /** Has the clip go on with the primary camera's next frame when [lens] set the pace. */
    fun forget(lens: CameraLens) {
        if (pace == lens) pace = null
        framesBehind = 0
    }

    private companion object {
        const val MAX_FRAMES_BEHIND = 4
    }
}

/** Sums up how drawing went, once a second. */
internal class FrameMeter(private val nanoTime: () -> Long = System::nanoTime) {
    private var windowStartNs = nanoTime()
    private var frameCount = 0
    private var drawTimeNs = 0L

    /** Counts a frame that took [drawTimeNs] to draw. Returns the numbers when a second is over. */
    fun add(drawTimeNs: Long): FrameStats? {
        frameCount++
        this.drawTimeNs += drawTimeNs
        val now = nanoTime()
        val windowNs = now - windowStartNs
        if (windowNs < WINDOW_NS) return null
        val stats = FrameStats(
            fps = frameCount * 1e9 / windowNs,
            drawMs = this.drawTimeNs / 1e6 / frameCount,
        )
        windowStartNs = now
        frameCount = 0
        this.drawTimeNs = 0
        return stats
    }

    private companion object {
        const val WINDOW_NS = 1_000_000_000L
    }
}
