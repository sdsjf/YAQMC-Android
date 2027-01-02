package org.yaqmc.android.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorePlayerOptimizationTest {
    private fun check(
        hasPublishedState: Boolean = true,
        playlistChanged: Boolean = false,
        indexChanged: Boolean = false,
        durationChanged: Boolean = false,
        shuffleChanged: Boolean = false,
        repeatChanged: Boolean = false,
        volumeChanged: Boolean = false,
        phaseChanged: Boolean = false,
        projectionChanged: Boolean = false,
        errorChanged: Boolean = false,
        nextPositionMs: Long = 10_000L,
        expectedPositionMs: Long = 10_000L,
    ) = shouldInvalidateCorePlayerState(
        hasPublishedState = hasPublishedState,
        playlistChanged = playlistChanged,
        indexChanged = indexChanged,
        durationChanged = durationChanged,
        shuffleChanged = shuffleChanged,
        repeatChanged = repeatChanged,
        volumeChanged = volumeChanged,
        phaseChanged = phaseChanged,
        projectionChanged = projectionChanged,
        errorChanged = errorChanged,
        nextPositionMs = nextPositionMs,
        expectedPositionMs = expectedPositionMs,
    )

    @Test fun skipsSteadyPositionTicksWithinTolerance() {
        assertFalse(check(nextPositionMs = 10_500L, expectedPositionMs = 10_000L))
        assertFalse(check(nextPositionMs = 8_501L, expectedPositionMs = 10_000L))
    }

    @Test fun invalidatesOnFirstPublishSeekJumpOrStateChange() {
        assertTrue(check(hasPublishedState = false))
        assertTrue(check(nextPositionMs = 11_500L, expectedPositionMs = 10_000L))
        assertTrue(check(nextPositionMs = 8_500L, expectedPositionMs = 10_000L))
        assertTrue(check(playlistChanged = true))
        assertTrue(check(indexChanged = true))
        assertTrue(check(durationChanged = true))
        assertTrue(check(shuffleChanged = true))
        assertTrue(check(repeatChanged = true))
        assertTrue(check(volumeChanged = true))
        assertTrue(check(phaseChanged = true))
        assertTrue(check(projectionChanged = true))
        assertTrue(check(errorChanged = true))
    }
}
