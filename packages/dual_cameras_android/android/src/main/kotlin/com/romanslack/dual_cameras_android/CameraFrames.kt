package com.romanslack.dual_cameras_android

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.opengl.EGLDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.util.Size
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.opengl.EGLExt

/**
 * The frames of one camera, the latest of them in an OpenGL texture. Used on the drawing thread,
 * with its context current.
 */
internal interface CameraFrames {
    /** Where the camera writes its frames. */
    val surface: Surface

    /**
     * Where a point of the upright picture lies in the texture. Both count from the bottom left,
     * as [SurfaceTexture.getTransformMatrix] has it.
     */
    val matrix: FloatArray

    /**
     * Puts the next frame into the texture and returns when the camera took it, in nanoseconds,
     * or null when there is none.
     */
    fun showNext(): Long?

    /** Only once the camera writes no more frames. */
    fun close()
}

/** Frames that arrive as for a preview, which every phone can send. */
internal class PreviewFrames(
    textureId: Int,
    size: Size,
    handler: Handler,
    onFrame: () -> Unit,
) : CameraFrames {
    private val texture = SurfaceTexture(textureId).apply {
        setDefaultBufferSize(size.width, size.height)
        setOnFrameAvailableListener({ onFrame() }, handler)
    }
    override val surface = Surface(texture)
    override val matrix = FloatArray(16)

    override fun showNext(): Long {
        texture.updateTexImage()
        texture.getTransformMatrix(matrix)
        return texture.timestamp
    }

    override fun close() {
        surface.release()
        texture.release()
    }
}

/**
 * Frames in memory a video encoder could read, though none does. Phones take that as recording a
 * clip, and some only then keep their full frame rate in a dim room.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class VideoFrames(
    private val display: EGLDisplay,
    private val textureId: Int,
    size: Size,
    sensorOrientation: Int,
    isFront: Boolean,
    handler: Handler,
    onFrame: () -> Unit,
) : CameraFrames {
    private val reader = ImageReader.newInstance(
        size.width,
        size.height,
        ImageFormat.PRIVATE,
        MAX_IMAGES,
        HardwareBuffer.USAGE_VIDEO_ENCODE or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
    ).apply { setOnImageAvailableListener({ onFrame() }, handler) }
    private var shownImage: Image? = null

    /** What was shown before may still be being drawn, so the camera gets it back a frame later. */
    private var previousImage: Image? = null

    override val surface: Surface = reader.surface
    override val matrix = sensorMatrixOf(sensorOrientation, isMirrored = isFront)

    override fun showNext(): Long? {
        val image = reader.acquireNextImage() ?: return null
        image.fence.use { it.awaitForever() }
        checkNotNull(image.hardwareBuffer).use(::showBuffer)
        previousImage?.close()
        previousImage = shownImage
        shownImage = image
        return image.timestamp
    }

    private fun showBuffer(buffer: HardwareBuffer) {
        val image = checkNotNull(EGLExt.eglCreateImageFromHardwareBuffer(display, buffer)) {
            "The phone cannot draw the camera's frames"
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        EGLExt.glEGLImageTargetTexture2DOES(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, image)
        EGLExt.eglDestroyImageKHR(display, image)
    }

    override fun close() = reader.close()

    private companion object {
        /** The two kept here and the one that comes in. */
        const val MAX_IMAGES = 3
    }
}

/** Turns a point of the upright picture into one of the sensor's, for [CameraFrames.matrix]. */
internal fun sensorMatrixOf(sensorOrientation: Int, isMirrored: Boolean): FloatArray {
    fun sensorPoint(x: Float, fromBottom: Float) =
        sensorPointOf(x, 1 - fromBottom, sensorOrientation, isMirrored)

    val origin = sensorPoint(0f, 0f)
    val right = sensorPoint(1f, 0f)
    val up = sensorPoint(0f, 1f)
    // Column by column.
    return floatArrayOf(
        right.x - origin.x, right.y - origin.y, 0f, 0f,
        up.x - origin.x, up.y - origin.y, 0f, 0f,
        0f, 0f, 1f, 0f,
        origin.x, origin.y, 0f, 1f,
    )
}
