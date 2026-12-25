package com.romanslack.dual_cameras_android

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Size
import android.view.Surface
import io.flutter.view.TextureRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws the frames of two cameras. Each camera goes into its own Flutter texture, which Flutter
 * lays out for the preview. While recording and for photos, both are also drawn together as
 * [layout] says, so a clip matches the preview.
 *
 * Created, and closed with [close], on the main thread; draws on a thread of its own.
 */
internal class DualCameraRenderer(
    textures: TextureRegistry,
    private val picture: DualResolution,
    /** The latest layout; the next frame uses it. */
    @Volatile var layout: DualCameraLayout,
    reportStats: Boolean,
    private val listener: Listener,
) {
    /** Called on the main thread. */
    interface Listener {
        /** The phone cannot draw the camera of [lens], or either of them without one. */
        fun onFailed(error: Exception, lens: CameraLens?)

        /** Called once a second, if asked for. */
        fun onStats(stats: FrameStats)
    }

    private val producers = CameraLens.entries.associateWith {
        textures.createSurfaceProducer().apply { setSize(picture.width, picture.height) }
    }

    /** The Flutter texture of each camera. */
    val textureIds: Map<CameraLens, Long> = producers.mapValues { it.value.id() }

    private val wholePicture = RectF(0f, 0f, picture.width.toFloat(), picture.height.toFloat())
    private val pictureAspectRatio = picture.width.toFloat() / picture.height

    private val mainHandler = Handler(Looper.getMainLooper())
    private val thread =
        HandlerThread("dual-camera", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    // Everything below is only used on the drawing thread.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null

    /** Keeps the context usable while nothing is drawn. */
    private var idleSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private val uniforms = mutableMapOf<String, Int>()
    private val previews = mutableMapOf<CameraLens, EGLSurface>()
    private val inputs = mutableMapOf<CameraLens, CameraInput>()

    /** Surfaces a camera may still write to; the context must outlive them. */
    private var openInputCount = 0
    private var recording: Recording? = null
    private var drawnLayout = layout
    private var bothCamerasCheck: BothCamerasCheck? = null

    /** When the cameras that are drawn delivered last, by [System.nanoTime]. Any thread reads it. */
    private val lastFrameTimes = ConcurrentHashMap<CameraLens, Long>()
    private val meter = if (reportStats) FrameMeter() else null
    private var isClosed = false

    /** What one camera delivers. */
    internal class CameraInput(
        val textureId: Int,
        val bufferSize: Size,
        val frames: CameraFrames,
        val onFirstFrame: () -> Unit,
    ) {
        var hasFrame = false

        /** Phones mount their cameras sideways, so the buffer's long side is the picture's height. */
        val aspectRatio: Float
            get() = minOf(bufferSize.width, bufferSize.height).toFloat() /
                maxOf(bufferSize.width, bufferSize.height)
    }

    private class Recording(val surface: EGLSurface, val width: Int, val height: Int) {
        val clock = FrameClock()
        val pacer = FramePacer()
        var hasFrame = false
    }

    init {
        val surfaces = producers.mapValues { it.value.surface }
        handler.post {
            reportFailure {
                setUp()
                surfaces.forEach(::showPreview)
            }
        }
        producers.forEach { (lens, producer) -> followSurface(lens, producer) }
    }

    /** Draws both cameras together on [surface] from now on, for every frame of one of them. */
    fun startRecording(surface: Surface, width: Int, height: Int) {
        val isStarted = runOnDrawingThread {
            check(!isClosed) { "The cameras are closed" }
            recording = Recording(createWindow(surface), width, height)
        }
        check(isStarted) { "Drawing is stuck" }
    }

    /** Returns once nothing is drawn on the recording's surface anymore. */
    fun stopRecording() {
        runOnDrawingThread {
            val recording = recording ?: return@runOnDrawingThread
            // A clip needs a frame, even one stopped before the camera delivered the next.
            if (!recording.hasFrame) {
                drawRecordingFrame(recording, layoutToDraw(), System.nanoTime())
            }
            this.recording = null
            destroySurface(recording.surface)
        }
    }

    /**
     * Draws the current picture, with [mirrorFront] in place of the layout's, and hands it to
     * [onPhoto] on the drawing thread.
     */
    fun takePhoto(mirrorFront: Boolean, onPhoto: (Result<Bitmap>) -> Unit) {
        val isPosted = handler.post { onPhoto(runCatching { drawPhoto(mirrorFront) }) }
        if (!isPosted) onPhoto(Result.failure(IllegalStateException("The cameras are closed")))
    }

    /** Stops drawing. The context goes once the cameras have let go of their surfaces. */
    fun close() {
        runOnDrawingThread {
            isClosed = true
            previews.values.forEach(::destroySurface)
            previews.clear()
            recording?.let { destroySurface(it.surface) }
            recording = null
            tearDownIfUnused()
        }
        producers.values.forEach { it.release() }
    }

    /**
     * Runs [block] on the drawing thread and waits for it. Throws here what [block] throws there.
     * Returns false when that thread has ended, or is too busy to have done it yet.
     */
    fun runOnDrawingThread(block: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        var failure: RuntimeException? = null
        val isPosted = handler.post {
            try {
                block()
            } catch (error: RuntimeException) {
                failure = error
            } finally {
                done.countDown()
            }
        }
        val isDone = isPosted && done.await(MAX_WAIT_MS, TimeUnit.MILLISECONDS)
        failure?.let { throw it }
        return isDone
    }

    private fun reportFailure(block: () -> Unit) {
        try {
            block()
        } catch (error: RuntimeException) {
            mainHandler.post { listener.onFailed(error, lens = null) }
        }
    }

    /**
     * Lets a camera write frames of [bufferSize]: [VideoFrames] when its [videoSensorOrientation]
     * is given, else [PreviewFrames]. Calls [onFirstFrame] on the main thread once the preview
     * shows one. Only on the drawing thread.
     */
    fun openInput(
        lens: CameraLens,
        bufferSize: Size,
        videoSensorOrientation: Int? = null,
        onFirstFrame: () -> Unit,
    ): CameraInput {
        check(!isClosed && program != 0) { "The cameras are closed" }
        val textureId = createCameraTexture()
        val onFrame = { onFrame(lens, textureId) }
        val frames =
            if (videoSensorOrientation != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                VideoFrames(
                    display, textureId, bufferSize, videoSensorOrientation,
                    isFront = lens == CameraLens.FRONT, handler, onFrame,
                )
            } else {
                PreviewFrames(textureId, bufferSize, handler, onFrame)
            }
        val input = CameraInput(textureId, bufferSize, frames, onFirstFrame)
        inputs[lens] = input
        openInputCount++
        return input
    }

    /**
     * Calls [onDelivered] on the main thread once both cameras delivered [frameCount] more frames,
     * unless one of them stops before. Another call takes the place of this one.
     */
    fun waitForBoth(frameCount: Int, onDelivered: () -> Unit) {
        handler.post { bothCamerasCheck = BothCamerasCheck(frameCount, onDelivered) }
    }

    /** Whether [lens] stopped delivering frames, after the first of them. */
    fun isStandingStill(lens: CameraLens): Boolean {
        val lastFrameTime = lastFrameTimes[lens] ?: return false
        return System.nanoTime() - lastFrameTime > STANDSTILL_NS
    }

    /**
     * Draws [lens] no more and lets a clip go on with the other camera, before this one closes.
     * Only on the drawing thread.
     */
    fun stopDrawing(lens: CameraLens) {
        inputs.remove(lens)
        lastFrameTimes.remove(lens)
        bothCamerasCheck = null
        recording?.pacer?.forget(lens)
    }

    /** Only on the drawing thread, once the camera writes no more frames. */
    fun closeInput(lens: CameraLens, input: CameraInput) {
        if (inputs[lens] === input) inputs.remove(lens)
        // Its last frame would show again when the camera comes back.
        if (input.hasFrame) previews[lens]?.let(::clear)
        input.frames.close()
        GLES20.glDeleteTextures(1, intArrayOf(input.textureId), 0)
        openInputCount--
        tearDownIfUnused()
    }

    private fun onFrame(lens: CameraLens, textureId: Int) {
        val input = inputs[lens]
        if (isClosed || input?.textureId != textureId) return
        try {
            showFrame(lens, input)
        } catch (error: Exception) {
            // Its next frames would fail too.
            inputs.remove(lens)
            mainHandler.post { listener.onFailed(error, lens) }
        }
    }

    private fun showFrame(lens: CameraLens, input: CameraInput) {
        makeCurrent(idleSurface)
        val drawStartNs = System.nanoTime()
        val cameraTimestampNs = input.frames.showNext() ?: return
        val isFirstFrame = !input.hasFrame
        input.hasFrame = true
        lastFrameTimes[lens] = drawStartNs

        val layout = layoutToDraw()
        previews[lens]?.let { preview ->
            makeCurrent(preview)
            GLES20.glViewport(0, 0, picture.width, picture.height)
            draw(lens, input, wholePicture, layout.mirrorFront, turn = upright)
            EGL14.eglSwapBuffers(display, preview)
        }
        recording?.let {
            if (it.pacer.isDue(lens, layout.primary)) {
                drawRecordingFrame(it, layout, cameraTimestampNs)
            }
        }
        if (lens == layout.primary) {
            meter?.add(System.nanoTime() - drawStartNs)?.let { stats ->
                mainHandler.post { listener.onStats(stats) }
            }
        }

        if (isFirstFrame) mainHandler.post(input.onFirstFrame)
        bothCamerasCheck?.takeIf { it.isPassedWith(lens) }?.let {
            bothCamerasCheck = null
            mainHandler.post(it.onPassed)
        }
    }

    /** The latest [layout]. One whose primary camera has yet to wake waits for its first frame. */
    private fun layoutToDraw(): DualCameraLayout {
        fun hasPicture(layout: DualCameraLayout) = inputs[layout.primary]?.hasFrame == true
        val latest = layout
        if (hasPicture(latest) || !hasPicture(drawnLayout)) drawnLayout = latest
        return drawnLayout
    }

    private fun drawRecordingFrame(
        recording: Recording,
        layout: DualCameraLayout,
        cameraTimestampNs: Long,
    ) {
        makeCurrent(recording.surface)
        GLES20.glViewport(0, 0, recording.width, recording.height)
        drawPicture(layout, layout.mirrorFront, turn = sideways)
        EGLExt.eglPresentationTimeANDROID(
            display,
            recording.surface,
            recording.clock.next(cameraTimestampNs),
        )
        EGL14.eglSwapBuffers(display, recording.surface)
        recording.hasFrame = true
    }

    private fun drawPhoto(mirrorFront: Boolean): Bitmap {
        val layout = layoutToDraw()
        check(!isClosed && inputs[layout.primary]?.hasFrame == true) { "The cameras are closed" }
        val surface = createBuffer(picture.width, picture.height)
        try {
            makeCurrent(surface)
            GLES20.glViewport(0, 0, picture.width, picture.height)
            // Pixels are read from the bottom row up, so an upside down picture reads upright.
            drawPicture(layout, mirrorFront, turn = upsideDown)
            val pixels = ByteBuffer.allocateDirect(picture.width * picture.height * 4)
                .order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(
                0,
                0,
                picture.width,
                picture.height,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                pixels,
            )
            val photo = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
            photo.copyPixelsFromBuffer(pixels)
            return photo
        } finally {
            destroySurface(surface)
        }
    }

    /** Draws the cameras that are awake as [layout] says, but for its mirrorFront. */
    private fun drawPicture(layout: DualCameraLayout, mirrorFront: Boolean, turn: FloatArray) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val primary = layout.primary
        inputs[primary]?.takeIf { it.hasFrame }?.let {
            draw(primary, it, layout.primaryRect, mirrorFront, turn)
        }
        if (layout.opacity <= 0f) return
        inputs[primary.other]?.takeIf { it.hasFrame }?.let {
            draw(
                primary.other,
                it,
                layout.secondaryRect,
                mirrorFront,
                turn,
                layout.cornerRadius,
                layout.borderWidth,
                layout.borderColor,
                layout.opacity,
            )
        }
    }

    private fun draw(
        lens: CameraLens,
        input: CameraInput,
        frame: RectF,
        mirrorFront: Boolean,
        turn: FloatArray,
        cornerRadius: Float = 0f,
        borderWidth: Float = 0f,
        borderColor: Int = Color.TRANSPARENT,
        opacity: Float = 1f,
    ) {
        if (frame.isEmpty) return
        // The preview's texture already shows the camera cut to the shape of the picture, and
        // Flutter cuts the frame out of that, so both cuts are made here as well.
        val pictureCrop = coverCrop(input.aspectRatio, pictureAspectRatio)
        val frameCrop = coverCrop(pictureAspectRatio, frame.width() / frame.height())
        // The front camera's frames come mirrored.
        val isTurnedBack = lens == CameraLens.FRONT && !mirrorFront

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)
        GLES20.glUniform1i(uniform("uCamera"), 0)
        GLES20.glUniformMatrix4fv(uniform("uCameraMatrix"), 1, false, input.frames.matrix, 0)
        GLES20.glUniformMatrix2fv(uniform("uTurn"), 1, false, turn, 0)
        GLES20.glUniform2f(
            uniform("uPicture"),
            picture.width.toFloat(),
            picture.height.toFloat(),
        )
        GLES20.glUniform4f(uniform("uFrame"), frame.left, frame.top, frame.width(), frame.height())
        GLES20.glUniform2f(
            uniform("uCrop"),
            pictureCrop.width * frameCrop.width * (if (isTurnedBack) -1 else 1),
            pictureCrop.height * frameCrop.height,
        )
        GLES20.glUniform1f(uniform("uRadius"), cornerRadius)
        GLES20.glUniform1f(uniform("uBorderWidth"), borderWidth)
        GLES20.glUniform4f(
            uniform("uBorderColor"),
            Color.red(borderColor) / 255f,
            Color.green(borderColor) / 255f,
            Color.blue(borderColor) / 255f,
            Color.alpha(borderColor) / 255f,
        )
        GLES20.glUniform1f(uniform("uOpacity"), opacity)
        GLES20.glUniform1f(
            uniform("uIsReduced"),
            if (frame.width() * 2 <= picture.width) 1f else 0f,
        )

        val corner = GLES20.glGetAttribLocation(program, "aCorner")
        GLES20.glEnableVertexAttribArray(corner)
        GLES20.glVertexAttribPointer(corner, 2, GLES20.GL_FLOAT, false, 0, corners)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun uniform(name: String): Int =
        uniforms.getOrPut(name) { GLES20.glGetUniformLocation(program, name) }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL display" }

        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        check(
            EGL14.eglChooseConfig(
                display, configAttributes, 0, configs, 0, configs.size, configCount, 0,
            ) && configCount[0] > 0,
        ) { "No EGL config" }
        config = configs[0]

        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "No EGL context" }
        idleSurface = createBuffer(1, 1)
        makeCurrent(idleSurface)
        program = createProgram()
    }

    /** Draws [lens]' following frames on [surface], for Flutter to show. */
    private fun showPreview(lens: CameraLens, surface: Surface) {
        previews.remove(lens)?.let(::destroySurface)
        val preview = createWindow(surface)
        makeCurrent(preview)
        // Never waits for Flutter, which takes no frames while it is not drawing.
        EGL14.eglSwapInterval(display, 0)
        previews[lens] = preview
        makeCurrent(idleSurface)
    }

    private fun clear(preview: EGLSurface) {
        makeCurrent(preview)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        EGL14.eglSwapBuffers(display, preview)
    }

    /** Flutter takes the preview's surface back when memory runs low, and brings a new one. */
    private fun followSurface(lens: CameraLens, producer: TextureRegistry.SurfaceProducer) {
        producer.setCallback(
            object : TextureRegistry.SurfaceProducer.Callback {
                override fun onSurfaceAvailable() {
                    val surface = producer.surface
                    handler.post {
                        if (!isClosed && program != 0) reportFailure { showPreview(lens, surface) }
                    }
                }

                override fun onSurfaceCleanup() {
                    runOnDrawingThread { previews.remove(lens)?.let(::destroySurface) }
                }
            },
        )
    }

    private fun tearDownIfUnused() {
        if (!isClosed || openInputCount > 0) return
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                display,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            if (idleSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, idleSurface)
            }
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
        }
        program = 0
        thread.quitSafely()
    }

    private fun createWindow(surface: Surface): EGLSurface {
        val window = EGL14.eglCreateWindowSurface(
            display, config, surface, intArrayOf(EGL14.EGL_NONE), 0,
        )
        check(window != null && window != EGL14.EGL_NO_SURFACE) { "No EGL window" }
        return window
    }

    private fun createBuffer(width: Int, height: Int): EGLSurface {
        val buffer = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE),
            0,
        )
        check(buffer != null && buffer != EGL14.EGL_NO_SURFACE) { "No EGL buffer" }
        return buffer
    }

    private fun makeCurrent(surface: EGLSurface) {
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun destroySurface(surface: EGLSurface) {
        makeCurrent(idleSurface)
        EGL14.eglDestroySurface(display, surface)
    }

    private fun createCameraTexture(): Int {
        makeCurrent(idleSurface)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(target, ids[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun createProgram(): Int {
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER))
        GLES20.glAttachShader(program, compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER))
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "Shaders do not link: ${GLES20.glGetProgramInfoLog(program)}" }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { "Shader does not compile: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    private companion object {
        const val MAX_WAIT_MS = 1_000L

        /** Longer than a camera needs to start anew, see [LensCamera.restart]. */
        const val STANDSTILL_NS = 1_500_000_000L

        // 2x2 matrices, column by column, that turn the finished picture.
        val upright = floatArrayOf(1f, 0f, 0f, 1f)
        val upsideDown = floatArrayOf(1f, 0f, 0f, -1f)

        /** A quarter turn to the left, which the clip's orientation hint turns back. */
        val sideways = floatArrayOf(0f, 1f, -1f, 0f)

        /** The corners of a frame, from its top left, as a triangle strip. */
        val corners: FloatBuffer = ByteBuffer.allocateDirect(8 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
                position(0)
            }

        const val VERTEX_SHADER = """
            attribute vec2 aCorner;
            uniform mat4 uCameraMatrix;
            uniform mat2 uTurn;
            uniform vec2 uPicture;
            uniform vec4 uFrame;
            uniform vec2 uCrop;
            varying vec2 vCameraPosition;
            varying vec2 vPixelAcross;
            varying vec2 vPixelDown;
            varying highp vec2 vFromCenter;

            void main() {
                vec2 position = (uFrame.xy + aCorner * uFrame.zw) / uPicture;
                vec2 upright = vec2(position.x * 2.0 - 1.0, 1.0 - position.y * 2.0);
                gl_Position = vec4(uTurn * upright, 0.0, 1.0);
                vec2 picture = (aCorner - 0.5) * uCrop + 0.5;
                vCameraPosition =
                    (uCameraMatrix * vec4(picture.x, 1.0 - picture.y, 0.0, 1.0)).xy;
                vPixelAcross = (uCameraMatrix * vec4(uCrop.x / uFrame.z, 0.0, 0.0, 0.0)).xy;
                vPixelDown = (uCameraMatrix * vec4(0.0, -uCrop.y / uFrame.w, 0.0, 0.0)).xy;
                vFromCenter = (aCorner - 0.5) * uFrame.zw;
            }
        """

        // Cuts the frame to a rounded rectangle and draws the border just inside its edge. A much
        // reduced picture flickers unless all of it counts, so a pixel is the mean of nine points.
        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uCamera;
            uniform highp vec4 uFrame;
            uniform float uRadius;
            uniform float uBorderWidth;
            uniform vec4 uBorderColor;
            uniform float uOpacity;
            uniform float uIsReduced;
            varying vec2 vCameraPosition;
            varying vec2 vPixelAcross;
            varying vec2 vPixelDown;
            varying highp vec2 vFromCenter;

            vec3 cameraColor() {
                if (uIsReduced < 0.5) return texture2D(uCamera, vCameraPosition).rgb;
                vec3 sum = vec3(0.0);
                for (int row = -1; row <= 1; row++) {
                    for (int column = -1; column <= 1; column++) {
                        vec2 offset = float(column) * vPixelAcross + float(row) * vPixelDown;
                        sum += texture2D(uCamera, vCameraPosition + offset / 3.0).rgb;
                    }
                }
                return sum / 9.0;
            }

            void main() {
                vec2 corner = abs(vFromCenter) - uFrame.zw * 0.5 + uRadius;
                float edge = length(max(corner, 0.0)) + min(max(corner.x, corner.y), 0.0) - uRadius;
                float shape = 1.0 - smoothstep(-0.5, 0.5, edge);
                float border = uBorderWidth > 0.0
                    ? smoothstep(-0.5, 0.5, edge + uBorderWidth) * uBorderColor.a
                    : 0.0;
                vec3 color = mix(cameraColor(), uBorderColor.rgb, border);
                gl_FragColor = vec4(color, 1.0) * shape * uOpacity;
            }
        """
    }
}
