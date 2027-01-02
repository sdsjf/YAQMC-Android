package org.yaqmc.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPowerPolicyTest {
    @Test fun progressPollingRunsOnlyWhenPlayingInForegroundAndNotOffloaded() {
        assertTrue(ExoProgressPollingPolicy.shouldPoll(isPlaying = true, isAppForeground = true, isSleepingForOffload = false))
        assertFalse(ExoProgressPollingPolicy.shouldPoll(isPlaying = false, isAppForeground = true, isSleepingForOffload = false))
        assertFalse(ExoProgressPollingPolicy.shouldPoll(isPlaying = true, isAppForeground = false, isSleepingForOffload = false))
        assertFalse(ExoProgressPollingPolicy.shouldPoll(isPlaying = true, isAppForeground = true, isSleepingForOffload = true))
    }

    @Test fun wakeLockReleasesDuringInterruptionOrAudioOffloadSleep() {
        assertTrue(PlaybackWakeLockPolicy.shouldHoldWakeLock(playbackResourcesHeld = true, awaitingInterruptionEnd = false, isSleepingForOffload = false))
        assertFalse(PlaybackWakeLockPolicy.shouldHoldWakeLock(playbackResourcesHeld = false, awaitingInterruptionEnd = false, isSleepingForOffload = false))
        assertFalse(PlaybackWakeLockPolicy.shouldHoldWakeLock(playbackResourcesHeld = true, awaitingInterruptionEnd = true, isSleepingForOffload = false))
        assertFalse(PlaybackWakeLockPolicy.shouldHoldWakeLock(playbackResourcesHeld = true, awaitingInterruptionEnd = false, isSleepingForOffload = true))
    }

    @Test fun serviceReadyWaiterDeliversImmediatelyOrOnceOnReadyAndHandlesTimeout() {
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val cancelled = mutableListOf<Int>()
        val waiter = ServiceReadyWaiter<String> { timeoutMs, action ->
            val index = scheduled.size
            scheduled += timeoutMs to action
            { cancelled += index }
        }

        val immediate = mutableListOf<String>()
        waiter.awaitOrRun("svc-now", 2_000L, { immediate += it }, { error("unexpected timeout") })
        assertEquals(listOf("svc-now"), immediate)
        assertTrue(scheduled.isEmpty())

        val deferred = mutableListOf<String>()
        var timedOut = 0
        waiter.awaitOrRun(null, 2_000L, { deferred += it }, { timedOut++ })
        waiter.awaitOrRun(null, 2_000L, { deferred += it }, { timedOut++ })
        waiter.onReady("svc-ready")
        assertEquals(listOf("svc-ready", "svc-ready"), deferred)
        assertEquals(listOf(0, 1), cancelled)
        // Running stale timeout after ready must be a no-op.
        scheduled[0].second()
        assertEquals(0, timedOut)

        var laterTimedOut = 0
        waiter.awaitOrRun(null, 500L, { error("should not deliver") }, { laterTimedOut++ })
        scheduled[2].second()
        assertEquals(1, laterTimedOut)
        // Ready after timeout must not double-deliver.
        waiter.onReady("late")
        assertEquals(1, laterTimedOut)
    }
}
