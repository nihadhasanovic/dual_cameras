package com.romanslack.dual_cameras_android

import android.content.SharedPreferences
import com.romanslack.dual_cameras_android.OpeningHistory.AppExit
import com.romanslack.dual_cameras_android.OpeningHistory.AppExit.Reason
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningHistoryTest {
    private val storage = FakePreferences()
    private var time = 1_000L

    /** The history as the app finds it when it starts, after its last run ended with [exit]. */
    private fun start(exit: AppExit? = null, versions: String = "1") =
        OpeningHistory(storage, versions, { time }) { exit }

    @Test
    fun `a new phone never ran both and may try`() {
        val history = start()

        assertFalse(history.haveBothRun)
        assertFalse(history.isHopeless)
        assertTrue(history.canUseVideoFrames)
    }

    @Test
    fun `a phone that ran both is known to in the next run of the app`() {
        start().apply {
            onTrying()
            onBothRun()
            onTriedEnough()
        }

        assertTrue(start().haveBothRun)
        assertFalse(start().isHopeless)
    }

    @Test
    fun `three failures in a row are enough`() {
        val history = start()
        repeat(2) { history.onFailed() }
        assertFalse(history.isHopeless)

        history.onFailed()

        assertTrue(history.isHopeless)
        assertTrue(start().isHopeless)
    }

    @Test
    fun `cameras that break down a moment after they started are failures in a row`() {
        val history = start()

        repeat(3) {
            history.onTrying()
            history.onBothRun()
            history.onFailed()
        }

        assertTrue(history.isHopeless)
    }

    @Test
    fun `only both cameras running for a while end a row of failures`() {
        val history = start()
        repeat(2) { history.onFailed() }
        history.onTriedEnough()
        history.onFailed()
        assertTrue(history.isHopeless)

        val other = OpeningHistory(FakePreferences(), "1", { time }) { null }
        repeat(2) { other.onFailed() }
        other.onBothSteady()
        other.onFailed()
        assertFalse(other.isHopeless)
    }

    @Test
    fun `a phone that never ran both and gives up its running camera is not tried again`() {
        val history = start()

        history.onRunningCameraLost()

        assertTrue(history.isHopeless)
    }

    @Test
    fun `a phone that ran both may lose the running camera to something else`() {
        val history = start()
        history.onBothRun()

        history.onRunningCameraLost()

        assertFalse(history.isHopeless)
        assertFalse(history.canUseVideoFrames)
    }

    @Test
    fun `one crash or a phone that went down is enough`() {
        start().onTrying()
        assertTrue(start(AppExit(Reason.CRASH, time + 1)).isHopeless)

        storage.edit().clear().apply()
        start().onTrying()
        assertTrue(start(exit = null).isHopeless)
    }

    @Test
    fun `a crash a moment after both cameras started counts too`() {
        start().apply {
            onTrying()
            onBothRun()
        }

        assertTrue(start(AppExit(Reason.CRASH, time + 1)).isHopeless)
    }

    @Test
    fun `a crash after the cameras were tried says nothing about them`() {
        start().apply {
            onTrying()
            onBothRun()
            onBothSteady()
        }

        assertFalse(start(AppExit(Reason.CRASH, time + 1)).isHopeless)
        assertTrue(start().canUseVideoFrames)
    }

    @Test
    fun `an app that was closed while it tried the cameras may try again`() {
        start().onTrying()

        assertTrue(start(AppExit(Reason.OTHER, time + 1)).canUseVideoFrames)
        // Only the end of the try is looked at, not those that follow.
        assertFalse(start(AppExit(Reason.CRASH, time + 1)).isHopeless)
    }

    @Test
    fun `cameras that got stuck or took all memory are failures`() {
        start().onTrying()
        val stuck = start(AppExit(Reason.OTHER, time + OpeningHistory.MAX_TRYING_MS + 1))
        assertFalse(stuck.canUseVideoFrames)
        assertFalse(stuck.isHopeless)

        storage.edit().clear().apply()
        start().onTrying()
        assertFalse(start(AppExit(Reason.OUT_OF_MEMORY, time + 1)).canUseVideoFrames)
    }

    @Test
    fun `another system or engine starts anew`() {
        start().apply {
            onBothRun()
            repeat(OpeningHistory.MAX_FAILURES) { onFailed() }
        }

        val history = start(versions = "2")

        assertFalse(history.isHopeless)
        assertFalse(history.haveBothRun)
    }

    @Test
    fun `refused video frames stay so while the phone works without them`() {
        val history = start()
        history.onVideoFramesRefused()
        history.onBothSteady()

        assertFalse(history.canUseVideoFrames)
        assertFalse(history.isHopeless)
    }
}

/** Preferences in memory. */
private class FakePreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll() = values
    override fun getString(key: String, default: String?) = values[key] as String? ?: default
    override fun getStringSet(key: String, default: Set<String>?) =
        throw UnsupportedOperationException()

    override fun getInt(key: String, default: Int) = values[key] as Int? ?: default
    override fun getLong(key: String, default: Long) = values[key] as Long? ?: default
    override fun getFloat(key: String, default: Float) = values[key] as Float? ?: default
    override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
    override fun contains(key: String) = key in values
    override fun edit() = Editor()
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) = Unit

    inner class Editor : SharedPreferences.Editor {
        private val changes = mutableListOf<() -> Unit>()

        private fun change(block: () -> Unit) = apply { changes += block }
        override fun putString(key: String, value: String?) = change { values[key] = value }
        override fun putStringSet(key: String, value: Set<String>?) = change { values[key] = value }
        override fun putInt(key: String, value: Int) = change { values[key] = value }
        override fun putLong(key: String, value: Long) = change { values[key] = value }
        override fun putFloat(key: String, value: Float) = change { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) = change { values[key] = value }
        override fun remove(key: String) = change { values.remove(key) }
        override fun clear() = change { values.clear() }
        override fun apply() = changes.forEach { it() }
        override fun commit(): Boolean {
            apply()
            return true
        }
    }
}
