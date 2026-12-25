package com.romanslack.dual_cameras_android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.util.Size
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.flutter.view.TextureRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real drawing and recording on a device, with painted frames in place of the cameras'.
 * Works on phones and emulators that cannot open two cameras. From the example's android folder:
 * `./gradlew :dual_cameras_android:connectedDebugAndroidTest`.
 */
@RunWith(AndroidJUnit4::class)
class DualCameraPipelineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val picture = DualResolution.HD720
    private val started = CountDownLatch(2)
    private lateinit var renderer: DualCameraRenderer

    /** Those of the cameras that are awake. */
    private val inputs = mutableMapOf<CameraLens, DualCameraRenderer.CameraInput>()

    /** The back camera is blue over green, the front one red, in a white framed square. */
    private val layout = LayoutMessage(
        primary = CameraLens.BACK,
        primaryRect = RectMessage(0.0, 0.0, 1.0, 1.0),
        secondaryRect = RectMessage(0.5, 0.1, 0.9, 0.325),
        cornerRadius = 0.0,
        borderWidth = 0.02,
        borderColor = 0xFFFFFFFF,
        opacity = 1.0,
        mirrorFront = true,
    )

    @Before
    fun open() {
        renderer = DualCameraRenderer(
            FakeTextures(),
            picture,
            DualCameraLayout(layout, picture),
            reportStats = false,
            object : DualCameraRenderer.Listener {
                override fun onFailed(error: Exception, lens: CameraLens?) = throw error
                override fun onStats(stats: FrameStats) = Unit
            },
        )
        CameraLens.entries.forEach(::wake)
        paintFrames()
        assertTrue("both cameras deliver", started.await(5, TimeUnit.SECONDS))
    }

    @After
    fun close() {
        renderer.close()
        renderer.runOnDrawingThread {
            inputs.forEach { (lens, input) -> renderer.closeInput(lens, input) }
        }
    }

    @Test
    fun photoIsUprightAndLaidOutAsAsked() = assertPictureIsRight(takePhoto(), tolerance = 8)

    @Test
    fun swappedPhotoShowsTheOtherCameraWhole() {
        renderer.layout =
            DualCameraLayout(layout.copy(primary = CameraLens.FRONT), picture)
        val photo = takePhoto()

        assertColor(Color.RED, photo, x = 0.1, y = 0.9, tolerance = 8)
        assertColor(Color.BLUE, photo, x = 0.7, y = 0.15, tolerance = 8)
    }

    @Test
    fun hiddenSecondaryCameraIsNotInThePhoto() {
        renderer.layout = DualCameraLayout(layout.copy(opacity = 0.0), picture)

        assertColor(Color.BLUE, takePhoto(), x = 0.7, y = 0.21, tolerance = 8)
    }

    @Test
    fun photoCanTurnTheMirroredFrontCameraBack() {
        renderer.layout =
            DualCameraLayout(layout.copy(primary = CameraLens.FRONT), picture)
        paint(CameraLens.FRONT, Color.RED, Color.BLUE) { Rect(0, 0, it.width / 2, it.height) }
        Thread.sleep(33)

        assertColor(Color.RED, takePhoto(mirrorFront = true), x = 0.1, y = 0.9, tolerance = 8)
        assertColor(Color.BLUE, takePhoto(mirrorFront = false), x = 0.1, y = 0.9, tolerance = 8)
    }

    @Test
    fun sleepingCameraIsNotInThePhotoUntilItsNextFrame() {
        putToSleep(CameraLens.FRONT)
        assertColor(Color.BLUE, takePhoto(), x = 0.7, y = 0.21, tolerance = 8)

        wake(CameraLens.FRONT)
        assertColor(Color.BLUE, takePhoto(), x = 0.7, y = 0.21, tolerance = 8)

        paintFrames()
        assertPictureIsRight(takePhoto(), tolerance = 8)
    }

    @Test
    fun layoutWaitsForTheFirstFrameOfItsPrimaryCamera() {
        putToSleep(CameraLens.FRONT)
        wake(CameraLens.FRONT)
        renderer.layout =
            DualCameraLayout(layout.copy(primary = CameraLens.FRONT), picture)
        assertColor(Color.GREEN, takePhoto(), x = 0.1, y = 0.9, tolerance = 8)

        paintFrames()
        assertColor(Color.RED, takePhoto(), x = 0.1, y = 0.9, tolerance = 8)
    }

    @Test
    fun bothDeliverOnlyOnceNeitherMissesAFrame() {
        val haveDelivered = CountDownLatch(1)
        renderer.waitForBoth(frameCount = 3) { haveDelivered.countDown() }
        repeat(5) {
            paint(CameraLens.BACK, Color.BLUE, Color.GREEN)
            Thread.sleep(33)
        }
        assertEquals("one camera is not both", 1L, haveDelivered.count)

        repeat(3) { paintFrames() }
        assertTrue("both deliver", haveDelivered.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun cameraWithoutNewFramesStandsStill() {
        repeat(60) {
            paint(CameraLens.BACK, Color.BLUE, Color.GREEN)
            Thread.sleep(33)
        }

        assertTrue(renderer.isStandingStill(CameraLens.FRONT))
        assertFalse(renderer.isStandingStill(CameraLens.BACK))

        putToSleep(CameraLens.FRONT)
        assertFalse("sleeps", renderer.isStandingStill(CameraLens.FRONT))
    }

    @Test
    fun clipIsUprightAndAsLongAsItWasRecorded() {
        val file = record { repeat(30) { paintFrames() } }
        val clip = MediaMetadataRetriever().apply { setDataSource(file.path) }

        assertEquals("90", clip.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
        val durationMs =
            clip.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        assertTrue("lasts $durationMs ms", durationMs in 700..1_600)
        // Encoded colors are not exact.
        assertPictureIsRight(checkNotNull(clip.getFrameAtTime(0)), tolerance = 60)
        clip.release()
        file.delete()
    }

    @Test
    fun clipGoesOnWhileOneCameraTakesOverFromTheOther() {
        putToSleep(CameraLens.FRONT)
        val file = record {
            repeat(10) { paintFrames() }
            wake(CameraLens.FRONT)
            repeat(5) { paintFrames() }
            renderer.layout =
                DualCameraLayout(layout.copy(primary = CameraLens.FRONT), picture)
            repeat(5) { paintFrames() }
            putToSleep(CameraLens.BACK)
            repeat(10) { paintFrames() }
        }

        val times = frameTimesOf(file)
        val steps = times.zipWithNext { time, next -> next - time }
        // A missing frame makes for a step of twice the usual length.
        assertTrue("steps evenly: $steps", steps.max() < steps.average() * 1.6)
        val clip = MediaMetadataRetriever().apply { setDataSource(file.path) }
        fun frameAt(timeUs: Long) = checkNotNull(
            clip.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST),
        )
        val first = frameAt(times.first())
        assertColor(Color.GREEN, first, x = 0.1, y = 0.9, tolerance = 60)
        assertColor(Color.BLUE, first, x = 0.7, y = 0.21, tolerance = 60)
        val last = frameAt(times.last())
        assertColor(Color.RED, last, x = 0.1, y = 0.9, tolerance = 60)
        assertColor(Color.RED, last, x = 0.7, y = 0.21, tolerance = 60)
        times.forEach { time ->
            // Of the back camera's green or the front one's red, never of neither.
            val color = frameAt(time).run { getPixel(width / 10, height * 9 / 10) }
            assertTrue("is black at $time", maxOf(Color.red(color), Color.green(color)) > 190)
        }
        clip.release()
        file.delete()
    }

    @Test
    fun clipStoppedAtOnceCanBePlayed() {
        val file = record {}
        val clip = MediaMetadataRetriever().apply { setDataSource(file.path) }

        assertTrue("has a frame", clip.getFrameAtTime(0) != null)
        clip.release()
        file.delete()
    }

    private fun record(whileRecording: () -> Unit): File {
        val recorder = DualCameraRecorder.start(
            context,
            File.createTempFile("pipeline", ".mp4", context.cacheDir),
            DualCameraRecorder.Settings(
                picture, VideoCodec.H264, hasAudio = false, maxDurationMs = 0,
            ),
            object : DualCameraRecorder.Listener {
                override fun onMaxDurationReached() = Unit
                override fun onError(message: String) = error(message)
            },
        )
        renderer.startRecording(recorder.surface, recorder.surfaceWidth, recorder.surfaceHeight)
        whileRecording()
        renderer.stopRecording()
        recorder.stop()
        return recorder.file
    }

    private fun frameTimesOf(file: File): List<Long> {
        val extractor = MediaExtractor().apply {
            setDataSource(file.path)
            selectTrack(0)
        }
        val times = generateSequence { extractor.sampleTime.takeIf { it >= 0 } }
            .onEach { extractor.advance() }
            .toList()
        extractor.release()
        return times.sorted()
    }

    private fun wake(lens: CameraLens) {
        renderer.runOnDrawingThread {
            inputs[lens] = renderer.openInput(lens, Size(1280, 720)) { started.countDown() }
        }
    }

    private fun putToSleep(lens: CameraLens) {
        val input = checkNotNull(inputs.remove(lens))
        renderer.runOnDrawingThread {
            renderer.stopDrawing(lens)
            renderer.closeInput(lens, input)
        }
    }

    private fun takePhoto(mirrorFront: Boolean = true): Bitmap {
        val done = CountDownLatch(1)
        var photo: Result<Bitmap>? = null
        renderer.takePhoto(mirrorFront) {
            photo = it
            done.countDown()
        }
        assertTrue("the photo is taken", done.await(5, TimeUnit.SECONDS))
        return checkNotNull(photo).getOrThrow()
    }

    /** Paints one frame of each camera that is awake and waits as long as a frame lasts. */
    private fun paintFrames() {
        if (CameraLens.FRONT in inputs) paint(CameraLens.FRONT, Color.RED, Color.RED)
        if (CameraLens.BACK in inputs) paint(CameraLens.BACK, Color.BLUE, Color.GREEN)
        Thread.sleep(33)
    }

    /** Paints [firstColor] on the [firstPart] of a frame, its top half, and [color] on the rest. */
    private fun paint(
        lens: CameraLens,
        firstColor: Int,
        color: Int,
        firstPart: (Canvas) -> Rect = { Rect(0, 0, it.width, it.height / 2) },
    ) {
        val surface = inputs.getValue(lens).frames.surface
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(color)
        canvas.save()
        canvas.clipRect(firstPart(canvas))
        canvas.drawColor(firstColor)
        canvas.restore()
        surface.unlockCanvasAndPost(canvas)
    }

    private fun assertPictureIsRight(bitmap: Bitmap, tolerance: Int) {
        assertTrue("is upright", bitmap.height > bitmap.width)
        assertColor(Color.BLUE, bitmap, x = 0.1, y = 0.1, tolerance)
        assertColor(Color.GREEN, bitmap, x = 0.1, y = 0.9, tolerance)
        assertColor(Color.RED, bitmap, x = 0.7, y = 0.21, tolerance)
        assertColor(Color.WHITE, bitmap, x = 0.51, y = 0.21, tolerance)
    }

    private fun assertColor(expected: Int, bitmap: Bitmap, x: Double, y: Double, tolerance: Int) {
        val actual = bitmap.getPixel((x * bitmap.width).toInt(), (y * bitmap.height).toInt())
        val isClose = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
            .all { channel -> abs(channel(expected) - channel(actual)) <= tolerance }
        assertTrue(
            "at $x, $y: expected ${Integer.toHexString(expected)}, " +
                "was ${Integer.toHexString(actual)}",
            isClose,
        )
    }

    /** Flutter's textures without Flutter. */
    private class FakeTextures : TextureRegistry {
        private var lastId = 0L

        override fun createSurfaceProducer(
            lifecycle: TextureRegistry.SurfaceLifecycle,
        ): TextureRegistry.SurfaceProducer = FakeProducer(++lastId)

        override fun createSurfaceTexture() = throw UnsupportedOperationException()
        override fun registerSurfaceTexture(surfaceTexture: SurfaceTexture) =
            throw UnsupportedOperationException()

        override fun createImageTexture() = throw UnsupportedOperationException()
    }

    private class FakeProducer(private val id: Long) : TextureRegistry.SurfaceProducer {
        private val texture = SurfaceTexture(false)
        private val surface = Surface(texture)
        private var width = 1
        private var height = 1

        override fun id() = id
        override fun setSize(width: Int, height: Int) {
            this.width = width
            this.height = height
            texture.setDefaultBufferSize(width, height)
        }

        override fun getWidth() = width
        override fun getHeight() = height
        override fun getSurface() = surface
        override fun getForcedNewSurface() = surface
        override fun setCallback(callback: TextureRegistry.SurfaceProducer.Callback) = Unit
        override fun scheduleFrame() = Unit
        override fun handlesCropAndRotation() = false
        override fun release() {
            surface.release()
            texture.release()
        }
    }
}
