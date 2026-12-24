package com.romanslack.dual_cameras_android

import android.content.Context
import android.media.CamcorderProfile
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File

/**
 * Records what is drawn on [surface] into [file]. The clip is laid out as phones save theirs:
 * sideways, with a hint to turn it upright.
 */
internal class DualCameraRecorder private constructor(
    private val recorder: MediaRecorder,
    val file: File,
    private val resolution: DualResolution,
) {
    val surface: Surface = recorder.surface

    /** The size of [surface], which lies on its side. */
    val surfaceWidth: Int
        get() = resolution.height
    val surfaceHeight: Int
        get() = resolution.width

    /** How to record. */
    class Settings(
        val resolution: DualResolution,
        val codec: VideoCodec,
        val hasAudio: Boolean,
        /** The longest the clip can get; 0 for no limit. */
        val maxDurationMs: Int,
    )

    /** Told on the main thread about what happens on its own while recording. */
    interface Listener {
        /** The clip reached its longest duration and ended. */
        fun onMaxDurationReached()
        fun onError(message: String)
    }

    /** Ends the clip. Fails, and deletes the file, when there was nothing to save. */
    fun stop() {
        try {
            recorder.stop()
        } catch (error: RuntimeException) {
            // One that failed while recording may still have saved what came before.
            if (!isPlayable(file)) {
                file.delete()
                throw NothingRecordedException(error)
            }
        } finally {
            recorder.release()
        }
    }

    /** Ends the clip without keeping it. */
    fun discard() {
        try {
            stop()
        } catch (error: NothingRecordedException) {
            return
        }
        file.delete()
    }

    companion object {
        private const val TAG = "DualCameraRecorder"
        private const val FRAME_RATE = 30
        private const val AUDIO_BIT_RATE = 128_000
        private const val AUDIO_SAMPLING_RATE = 48_000
        private const val AUDIO_CHANNELS = 1

        private const val H264_BITS_PER_PIXEL = 0.2
        private const val HEVC_BITS_PER_PIXEL = 0.13

        /**
         * Starts recording with [settings], or with the nearest to them the phone can encode next
         * to two open cameras.
         */
        fun start(
            context: Context,
            file: File,
            settings: Settings,
            listener: Listener,
        ): DualCameraRecorder {
            var failure: Exception? = null
            for ((codec, resolution) in formatsFor(settings.codec, settings.resolution)) {
                val recorder = createRecorder(context)
                try {
                    recorder.configure(file, settings, codec, resolution)
                    recorder.setOnInfoListener { _, event, _ ->
                        if (event == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                            listener.onMaxDurationReached()
                        }
                    }
                    recorder.setOnErrorListener { _, error, detail ->
                        listener.onError("The recording failed: $error, $detail")
                    }
                    recorder.prepare()
                    recorder.start()
                    return DualCameraRecorder(recorder, file, resolution)
                } catch (error: Exception) {
                    Log.w(TAG, "Could not record $codec at $resolution", error)
                    recorder.release()
                    failure = error
                }
            }
            file.delete()
            throw checkNotNull(failure)
        }

        /** What to try, best first. */
        fun formatsFor(
            codec: VideoCodec,
            resolution: DualResolution,
        ): List<Pair<VideoCodec, DualResolution>> {
            val resolutions = DualResolution.entries.filter { it <= resolution }.reversed()
            return listOf(codec, VideoCodec.H264).distinct().flatMap { triedCodec ->
                resolutions.map { triedCodec to it }
            }
        }

        private fun isPlayable(file: File): Boolean {
            val clip = MediaMetadataRetriever()
            return try {
                clip.setDataSource(file.path)
                clip.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != null
            } catch (_: RuntimeException) {
                false
            } finally {
                clip.release()
            }
        }

        /** How the phone's own camera app records clips of this size, if known. */
        @Suppress("DEPRECATION")
        private fun profileOf(resolution: DualResolution): CamcorderProfile? {
            val quality = when (resolution) {
                DualResolution.SD480 -> CamcorderProfile.QUALITY_480P
                DualResolution.HD720 -> CamcorderProfile.QUALITY_720P
                DualResolution.HD1080 -> CamcorderProfile.QUALITY_1080P
            }
            return if (CamcorderProfile.hasProfile(quality)) CamcorderProfile.get(quality) else null
        }

        /** The least bits for a good picture. */
        fun bitRateFor(codec: VideoCodec, resolution: DualResolution): Int {
            val bitsPerPixel = when (codec) {
                VideoCodec.H264 -> H264_BITS_PER_PIXEL
                VideoCodec.HEVC -> HEVC_BITS_PER_PIXEL
            }
            return (resolution.width * resolution.height * FRAME_RATE * bitsPerPixel).toInt()
        }

        private fun MediaRecorder.configure(
            file: File,
            settings: Settings,
            codec: VideoCodec,
            resolution: DualResolution,
        ) {
            if (settings.hasAudio) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(
                when (codec) {
                    VideoCodec.H264 -> MediaRecorder.VideoEncoder.H264
                    VideoCodec.HEVC -> MediaRecorder.VideoEncoder.HEVC
                },
            )
            setVideoSize(resolution.height, resolution.width)
            setVideoFrameRate(FRAME_RATE)
            val profile = profileOf(resolution)
            setVideoEncodingBitRate(
                maxOf(bitRateFor(codec, resolution), profile?.videoBitRate ?: 0),
            )
            if (settings.hasAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(maxOf(AUDIO_BIT_RATE, profile?.audioBitRate ?: 0))
                setAudioSamplingRate(AUDIO_SAMPLING_RATE)
                setAudioChannels(profile?.audioChannels ?: AUDIO_CHANNELS)
            }
            setOrientationHint(90)
            if (settings.maxDurationMs > 0) setMaxDuration(settings.maxDurationMs)
            setOutputFile(file.absolutePath)
        }

        @Suppress("DEPRECATION")
        private fun createRecorder(context: Context): MediaRecorder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                MediaRecorder()
            }
    }
}

/** The recording ended before it had a frame to save. */
internal class NothingRecordedException(cause: Throwable) :
    Exception("Nothing was recorded", cause)
