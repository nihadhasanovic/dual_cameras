package com.romanslack.dual_cameras_android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
