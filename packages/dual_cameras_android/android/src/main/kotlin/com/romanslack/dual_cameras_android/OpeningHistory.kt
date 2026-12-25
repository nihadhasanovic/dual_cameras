package com.romanslack.dual_cameras_android

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Remembers how running the cameras went, as many phones do not tell whether they can run both.
 * Opening a single one counts too, as it can fail and crash in the same ways. Starts anew when the
 * phone gets another system or this package another [ENGINE_VERSION], as either may have been at
 * fault. Reads and writes files, so not on the main thread.
 *
 * Made once in the life of the app's process, as it first looks at how the last one ended.
 */
internal class OpeningHistory(
    private val storage: SharedPreferences,
    versions: String,
    private val now: () -> Long,
    firstExitSince: (time: Long) -> AppExit?,
) {
    private val failures: Int
        get() = storage.getInt(FAILURES, 0)

    /** Whether the phone failed too often to try again. */
    val isHopeless: Boolean
        get() = failures >= MAX_FAILURES

    /** Whether both cameras once delivered their pictures together. */
    val haveBothRun: Boolean
        get() = storage.getBoolean(HAVE_BOTH_RUN, false)

    /** Whether to ask the cameras for [VideoFrames], which some phones may not get along with. */
    val canUseVideoFrames: Boolean
        get() = failures == 0

    init {
        if (storage.getString(VERSIONS, null) != versions) {
            storage.edit().clear().putString(VERSIONS, versions).apply()
        } else if (storage.contains(TRYING_SINCE)) {
            val start = storage.getLong(TRYING_SINCE, 0)
            end(failuresAfter(firstExitSince(start), start))
        }
    }

    /** What the failures come to when the app ended while the cameras were still being tried. */
    private fun failuresAfter(exit: AppExit?, start: Long): Int = when {
        // May have taken the app, or the whole phone, down with it. That must not happen twice.
        exit == null || exit.reason == AppExit.Reason.CRASH -> MAX_FAILURES
        exit.reason == AppExit.Reason.OUT_OF_MEMORY -> failures + 1
        // Trying never takes that long, unless the phone's cameras are stuck.
        exit.time - start > MAX_TRYING_MS -> failures + 1
        // The user or the system closed the app.
        else -> failures
    }

    /** The cameras are about to open. From now until the try ends, a crash counts against them. */
    fun onTrying() {
        // Written at once, as the phone may be gone a moment later.
        storage.edit().putLong(TRYING_SINCE, now()).commit()
    }

    fun onVideoFramesRefused() =
        storage.edit().putInt(FAILURES, maxOf(failures, 1)).apply()

    /** Both cameras deliver. The try goes on, as some phones only break down a moment later. */
    fun onBothRun() = storage.edit().putBoolean(HAVE_BOTH_RUN, true).apply()

    /**
     * Both ran for a good while, which ends a row of failures. One that may have been about the
     * [VideoFrames] stays.
     */
    fun onBothSteady() = end(minOf(failures, 1))

    /** The cameras closed without a failure, or a single one runs, which says nothing of both. */
    fun onTriedEnough() = end(failures)

    fun onFailed() = end(failures + 1)

    /**
     * The camera that ran already stopped as the other one opened. On a phone that never ran both,
     * that shows it cannot.
     */
    fun onRunningCameraLost() = end(if (haveBothRun) failures + 1 else MAX_FAILURES)

    private fun end(failures: Int) =
        storage.edit().putInt(FAILURES, failures).remove(TRYING_SINCE).apply()

    /** How the app's process ended. */
    class AppExit(val reason: Reason, val time: Long) {
        enum class Reason { CRASH, OUT_OF_MEMORY, OTHER }
    }

    companion object {
        /** Raise it with a change that may help phones that failed before, so they try again. */
        private const val ENGINE_VERSION = 1

        private const val VERSIONS = "versions"
        private const val FAILURES = "failures"
        private const val HAVE_BOTH_RUN = "have_both_run"
        private const val TRYING_SINCE = "trying_since"
        const val MAX_FAILURES = 3

        /** Longer than opening the cameras and the time until they count as steady together. */
        const val MAX_TRYING_MS = 60_000L

        private var instance: OpeningHistory? = null

        @Synchronized
        fun of(context: Context): OpeningHistory = instance ?: OpeningHistory(
            context.getSharedPreferences("dual_cameras", Context.MODE_PRIVATE),
            "${Build.FINGERPRINT} $ENGINE_VERSION",
            System::currentTimeMillis,
        ) { time ->
            // Older phones do not tell.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                null
            } else {
                firstExitSince(context, time)
            }
        }.also { instance = it }

        /** Null when the whole phone went down, as nothing is noted then. */
        @RequiresApi(Build.VERSION_CODES.R)
        private fun firstExitSince(context: Context, time: Long): AppExit? =
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 0)
                // The latest comes first. The app may have run and ended again since.
                .lastOrNull {
                    it.processName == context.applicationInfo.processName && it.timestamp >= time
                }
                ?.let { AppExit(reasonOf(it), it.timestamp) }

        @RequiresApi(Build.VERSION_CODES.R)
        private fun reasonOf(exit: ApplicationExitInfo): AppExit.Reason = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            -> AppExit.Reason.CRASH
            // Many phones only tell that the process was killed.
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            -> AppExit.Reason.OUT_OF_MEMORY
            else -> AppExit.Reason.OTHER
        }
    }
}
