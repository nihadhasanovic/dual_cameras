package com.romanslack.dual_cameras_android

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Remembers how opening the cameras went, as many phones do not tell whether they can run both.
 * Opening a single one counts too, as it can fail and crash in the same ways. Starts anew when the
 * phone gets another system or the app another version, as either may have been at fault. Reads and
 * writes files, so not on the main thread.
 */
internal class OpeningHistory(private val context: Context) {
    private val storage = context.getSharedPreferences("dual_cameras", Context.MODE_PRIVATE)
    private val failures: Int
        get() = storage.getInt(FAILURES, 0)

    init {
        checkLastOpening()
    }

    /** Whether the phone failed too often to try again. */
    val isHopeless: Boolean
        get() = failures >= MAX_FAILURES

    /** Whether to ask the cameras for [VideoFrames], which some phones may not get along with. */
    val canUseVideoFrames: Boolean
        get() = failures == 0

    /**
     * An opening that never ended may have taken the app, or the whole phone, down with it. That
     * must not happen twice. Checked once in the life of the app's process, as later on the opening can be
     * one that is still running.
     */
    private fun checkLastOpening() = synchronized(OpeningHistory) {
        if (isLastOpeningChecked) return
        isLastOpeningChecked = true
        val appUpdateTime =
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val versions = "${Build.FINGERPRINT} $appUpdateTime"
        if (storage.getString(VERSIONS, null) != versions) {
            storage.edit().clear().putString(VERSIONS, versions).apply()
        } else if (storage.contains(OPENING_SINCE)) {
            end(if (hasCrashedSince(storage.getLong(OPENING_SINCE, 0))) MAX_FAILURES else failures)
        }
    }

    /** Whether the app or the phone broke down, rather than the user or the system closing the app. */
    private fun hasCrashedSince(time: Long): Boolean {
        // Older phones do not tell.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        // Nothing is noted when the whole phone goes down.
        val exit = lastExit()?.takeIf { it.timestamp >= time } ?: return true
        return exit.reason == ApplicationExitInfo.REASON_CRASH ||
            exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            exit.reason == ApplicationExitInfo.REASON_ANR
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun lastExit(): ApplicationExitInfo? =
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 0)
            .firstOrNull { it.processName == context.applicationInfo.processName }

    fun onOpening() {
        // Written at once, as the phone may be gone a moment later.
        storage.edit().putLong(OPENING_SINCE, System.currentTimeMillis()).commit()
    }

    fun onVideoFramesRefused() = storage.edit().putInt(FAILURES, 1).apply()

    /**
     * Only failures in a row count, but one that ended the [VideoFrames] stays. One camera alone
     * does not end the row, as it does not show that the phone can run both.
     */
    fun onOpened(areBothOpen: Boolean) = end(if (areBothOpen) minOf(failures, 1) else failures)

    /** @param isPhonesFault whether the phone may not be able to run both cameras. */
    fun onFailed(isPhonesFault: Boolean) = end(if (isPhonesFault) failures + 1 else failures)

    private fun end(failures: Int) =
        storage.edit().putInt(FAILURES, failures).remove(OPENING_SINCE).apply()

    private companion object {
        const val VERSIONS = "versions"
        const val FAILURES = "failures"
        const val OPENING_SINCE = "opening_since"
        const val MAX_FAILURES = 3
        var isLastOpeningChecked = false
    }
}
