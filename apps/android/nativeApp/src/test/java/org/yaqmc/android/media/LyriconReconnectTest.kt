package org.yaqmc.android.media

import kotlin.test.Test
import kotlin.test.assertEquals

class LyriconReconnectTest {
    @Test
    fun `reconnect target covers all track and lyric availability combinations`() {
        assertEquals(LyriconSyncTarget.NONE, lyriconReconnectTarget(hasTrack = false, hasLyrics = false))
        assertEquals(LyriconSyncTarget.NONE, lyriconReconnectTarget(hasTrack = false, hasLyrics = true))
        assertEquals(LyriconSyncTarget.TRACK_METADATA, lyriconReconnectTarget(hasTrack = true, hasLyrics = false))
        assertEquals(LyriconSyncTarget.FULL_LYRICS, lyriconReconnectTarget(hasTrack = true, hasLyrics = true))
    }
}
