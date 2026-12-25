package com.romanslack.dual_cameras_android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DualCameraLayoutTest {
    @Test
    fun `a round frame shows the middle of an upright picture`() {
        val crop = coverCrop(pictureAspectRatio = 9f / 16, frameAspectRatio = 1f)

        assertEquals(1f, crop.width, 0.001f)
        assertEquals(9f / 16, crop.height, 0.001f)
    }

    @Test
    fun `a picture wider than its frame loses its sides`() {
        val crop = coverCrop(pictureAspectRatio = 3f / 4, frameAspectRatio = 9f / 16)

        assertEquals(0.75f, crop.width, 0.001f)
        assertEquals(1f, crop.height, 0.001f)
    }

    @Test
    fun `the top left of the back camera's picture is the bottom left of its sensor`() {
        val point = sensorPointOf(0.1f, 0.2f, sensorOrientation = 90, isMirrored = false)

        assertEquals(Point(0.2f, 0.9f), point)
    }

    @Test
    fun `the top left of the front camera's mirrored picture is the bottom right of its sensor`() {
        val point = sensorPointOf(0.1f, 0.2f, sensorOrientation = 270, isMirrored = true)

        assertEquals(Point(0.8f, 0.9f), point)
    }

    @Test
    fun `frames stamped with the microphone's clock keep their time`() {
        val clock = FrameClock(nanoTime = { 1_000 * MS }, elapsedRealtimeNanos = { 9_000 * MS })

        assertEquals(960 * MS, clock.next(960 * MS))
    }

    @Test
    fun `frames stamped with the clock that counts sleep move to the microphone's clock`() {
        val clock = FrameClock(nanoTime = { 1_000 * MS }, elapsedRealtimeNanos = { 9_000 * MS })

        assertEquals(960 * MS, clock.next(8_960 * MS))
    }

    @Test
    fun `an older frame of the other camera still comes after the last one`() {
        val clock = FrameClock(nanoTime = { 1_000 * MS }, elapsedRealtimeNanos = { 1_000 * MS })
        val lastFrameTimeNs = clock.next(960 * MS)

        assertEquals(lastFrameTimeNs + MS, clock.next(950 * MS))
    }

    @Test
    fun `the back camera's video frames are turned upright`() {
        val matrix = sensorMatrixOf(sensorOrientation = 90, isMirrored = false)

        // The matrix counts from the bottom left, the sensor from its top left.
        assertPoint(sensorPointOf(0.1f, 0.2f, 90, false), matrix, x = 0.1f, fromBottom = 0.8f)
        assertPoint(sensorPointOf(1f, 1f, 90, false), matrix, x = 1f, fromBottom = 0f)
    }

    @Test
    fun `the front camera's video frames are turned upright and mirrored`() {
        val matrix = sensorMatrixOf(sensorOrientation = 270, isMirrored = true)

        assertPoint(sensorPointOf(0.1f, 0.2f, 270, true), matrix, x = 0.1f, fromBottom = 0.8f)
        assertPoint(sensorPointOf(0f, 0f, 270, true), matrix, x = 0f, fromBottom = 1f)
    }

    private fun assertPoint(expected: Point, matrix: FloatArray, x: Float, fromBottom: Float) {
        assertEquals(expected.x, matrix[0] * x + matrix[4] * fromBottom + matrix[12], 0.001f)
        assertEquals(expected.y, matrix[1] * x + matrix[5] * fromBottom + matrix[13], 0.001f)
    }

    @Test
    fun `a clip keeps the pace of one camera when the cameras swap`() {
        val pacer = FramePacer()

        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.BACK))
        assertFalse(pacer.isDue(CameraLens.FRONT, primary = CameraLens.BACK))
        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.FRONT))
        assertFalse(pacer.isDue(CameraLens.FRONT, primary = CameraLens.FRONT))
        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.FRONT))
    }

    @Test
    fun `a clip starts with the primary camera's next frame`() {
        val pacer = FramePacer()

        assertFalse(pacer.isDue(CameraLens.BACK, primary = CameraLens.FRONT))
        assertTrue(pacer.isDue(CameraLens.FRONT, primary = CameraLens.FRONT))
    }

    @Test
    fun `a clip goes on with the next frame when the camera that set its pace sleeps`() {
        val pacer = FramePacer()
        assertFalse(pacer.isDue(CameraLens.FRONT, primary = CameraLens.BACK))
        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.FRONT))

        pacer.forget(CameraLens.BACK)

        assertTrue(pacer.isDue(CameraLens.FRONT, primary = CameraLens.FRONT))
        assertTrue(pacer.isDue(CameraLens.FRONT, primary = CameraLens.FRONT))
    }

    @Test
    fun `a clip keeps its pace when the other camera sleeps and wakes`() {
        val pacer = FramePacer()
        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.BACK))

        pacer.forget(CameraLens.FRONT)

        assertFalse(pacer.isDue(CameraLens.FRONT, primary = CameraLens.FRONT))
        assertTrue(pacer.isDue(CameraLens.BACK, primary = CameraLens.FRONT))
    }

    @Test
    fun `a camera at half the pace hands over to the other one`() {
        val pacer = FramePacer()
        // The front camera sends 15 frames a second, the back one 30.
        val frames = List(10) { listOf(CameraLens.FRONT, CameraLens.BACK, CameraLens.BACK) }.flatten()

        val drawn = frames.filter { pacer.isDue(it, primary = CameraLens.FRONT) }

        assertEquals(List(3) { CameraLens.FRONT } + List(15) { CameraLens.BACK }, drawn)
    }

    @Test
    fun `a camera whose frames come late, but all of them, keeps the pace`() {
        val pacer = FramePacer()
        val late = listOf(CameraLens.FRONT, CameraLens.FRONT, CameraLens.FRONT)
        val frames = List(10) { late + List(3) { CameraLens.BACK } }.flatten()

        val drawn = frames.filter { pacer.isDue(it, primary = CameraLens.BACK) }

        assertEquals(List(30) { CameraLens.BACK }, drawn)
    }

    @Test
    fun `the meter reports once a second`() {
        var now = 0L
        val meter = FrameMeter(nanoTime = { now })

        repeat(29) {
            now += 1_000 * MS / 30
            assertNull(meter.add(drawTimeNs = 4 * MS))
        }
        now = 1_000 * MS
        val stats = checkNotNull(meter.add(drawTimeNs = 4 * MS))

        assertEquals(30.0, stats.fps, 0.001)
        assertEquals(4.0, stats.drawMs, 0.001)
        assertNull(meter.add(drawTimeNs = 4 * MS))
    }

    private companion object {
        const val MS = 1_000_000L
    }

    @Test
    fun `both cameras deliver once neither misses a frame`() {
        val check = BothCamerasCheck(frameCount = 2) {}

        assertFalse(check.isPassedWith(CameraLens.BACK))
        assertFalse(check.isPassedWith(CameraLens.BACK))
        // More frames of one camera do not make up for the other one.
        assertFalse(check.isPassedWith(CameraLens.BACK))
        assertFalse(check.isPassedWith(CameraLens.FRONT))
        assertTrue(check.isPassedWith(CameraLens.FRONT))
    }
}
