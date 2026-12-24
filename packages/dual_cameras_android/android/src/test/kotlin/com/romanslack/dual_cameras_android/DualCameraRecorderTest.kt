package com.romanslack.dual_cameras_android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DualCameraRecorderTest {
    @Test
    fun `falls back to smaller sizes, then to the codec every phone has`() {
        assertEquals(
            listOf(
                VideoCodec.HEVC to DualResolution.HD720,
                VideoCodec.HEVC to DualResolution.SD480,
                VideoCodec.H264 to DualResolution.HD720,
                VideoCodec.H264 to DualResolution.SD480,
            ),
            DualCameraRecorder.formatsFor(VideoCodec.HEVC, DualResolution.HD720),
        )
    }

    @Test
    fun `tries each format once`() {
        val formats = DualCameraRecorder.formatsFor(VideoCodec.H264, DualResolution.HD1080)

        assertEquals(formats.distinct(), formats)
        assertEquals(VideoCodec.H264 to DualResolution.HD1080, formats.first())
    }

    @Test
    fun `larger clips get more bits, HEVC fewer than H264`() {
        val hd1080 = DualCameraRecorder.bitRateFor(VideoCodec.H264, DualResolution.HD1080)

        assertTrue(hd1080 in 12_000_000..13_000_000)
        assertTrue(DualCameraRecorder.bitRateFor(VideoCodec.H264, DualResolution.HD720) < hd1080)
        assertTrue(DualCameraRecorder.bitRateFor(VideoCodec.HEVC, DualResolution.HD1080) < hd1080)
    }
}
