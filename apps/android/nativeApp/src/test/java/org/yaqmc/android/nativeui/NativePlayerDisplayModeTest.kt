package org.yaqmc.android.nativeui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativePlayerDisplayModeTest {
    @Test
    fun `selectHighRefreshModeId never crosses physical resolution`() {
        val current = DisplayModeSpec(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 60f)
        val supported = listOf(
            current,
            DisplayModeSpec(modeId = 2, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 90f),
            DisplayModeSpec(modeId = 3, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 120f),
        )
        assertEquals(2, selectHighRefreshModeId(current, supported))
    }

    @Test
    fun `selectHighRefreshModeId prefers 115 to 130Hz over 144Hz at matching resolution`() {
        val current = DisplayModeSpec(modeId = 1, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 60f)
        val supported = listOf(
            current,
            DisplayModeSpec(modeId = 2, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 120f),
            DisplayModeSpec(modeId = 3, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 144f),
        )
        assertEquals(2, selectHighRefreshModeId(current, supported))
    }

    @Test
    fun `selectHighRefreshModeId falls back to highest rate when no preferred band exists`() {
        val current = DisplayModeSpec(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 60f)
        val supported = listOf(
            current,
            DisplayModeSpec(modeId = 2, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 90f),
        )
        assertEquals(2, selectHighRefreshModeId(current, supported))
    }

    @Test
    fun `selectHighRefreshModeId handles empty unmatched and null current modes safely`() {
        val current = DisplayModeSpec(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 60f)
        assertNull(selectHighRefreshModeId(current, emptyList()))
        assertNull(
            selectHighRefreshModeId(
                current,
                listOf(DisplayModeSpec(modeId = 2, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 120f)),
            ),
        )
        assertNull(
            selectHighRefreshModeId(
                null,
                listOf(
                    DisplayModeSpec(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 60f),
                    DisplayModeSpec(modeId = 2, physicalWidth = 1440, physicalHeight = 3200, refreshRate = 120f),
                ),
            ),
        )
        assertEquals(
            2,
            selectHighRefreshModeId(
                null,
                listOf(
                    DisplayModeSpec(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 60f),
                    DisplayModeSpec(modeId = 2, physicalWidth = 1080, physicalHeight = 2400, refreshRate = 120f),
                ),
            ),
        )
    }

    @Test
    fun `shouldRequestHighRefresh requires visible lyrics and active playback`() {
        assertTrue(shouldRequestHighRefresh(lyricsVisible = true, playing = true, phase = "playing"))
        assertFalse(shouldRequestHighRefresh(lyricsVisible = false, playing = true, phase = "playing"))
        assertFalse(shouldRequestHighRefresh(lyricsVisible = true, playing = false, phase = "playing"))
        assertFalse(shouldRequestHighRefresh(lyricsVisible = true, playing = true, phase = "paused"))
        assertFalse(shouldRequestHighRefresh(lyricsVisible = true, playing = true, phase = "loading"))
    }
}
