package org.yaqmc.android.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.json.JSONObject
import org.yaqmc.android.nativeui.LyricLine
import org.yaqmc.android.nativeui.Lyrics

class SessionLyricsMetadataTest {
    private val sampleLyrics = Lyrics(
        songId = "song-1",
        offset = 200L,
        synchronized = true,
        lines = listOf(
            LyricLine(start = 1_000L, end = 3_000L, text = "First line"),
            LyricLine(start = 3_000L, end = 5_000L, text = "   "),
            LyricLine(start = 6_000L, end = 8_000L, text = "Second\r\nline"),
            LyricLine(start = 10_000L, end = null, text = "Last line"),
        ),
    )

    @Test
    fun `sessionLyricLineIndex tracks active line and holds through gaps`() {
        // Lyrics.time(pos, adj) = pos + adj - offset (offset = 200).
        assertEquals(-1, sessionLyricLineIndex(sampleLyrics, 1_199L, 0L))
        assertEquals(0, sessionLyricLineIndex(sampleLyrics, 1_200L, 0L))
        // Blank line at 3_000ms (media 3_200ms) keeps the previous non-blank line visible.
        assertEquals(0, sessionLyricLineIndex(sampleLyrics, 4_500L, 0L))
        // Positive adjustment advances lyrics.
        assertEquals(2, sessionLyricLineIndex(sampleLyrics, 5_900L, 300L))
        assertEquals(3, sessionLyricLineIndex(sampleLyrics, 20_000L, 0L))

        val unsynced = sampleLyrics.copy(synchronized = false)
        assertEquals(-1, sessionLyricLineIndex(unsynced, 5_000L, 0L))
    }

    @Test
    fun `nextSessionLyricStart returns next non-blank line in media time`() {
        assertEquals(1_200L, nextSessionLyricStart(sampleLyrics, -1, 0L))
        // Skips blank line at index 1.
        assertEquals(6_200L, nextSessionLyricStart(sampleLyrics, 0, 0L))
        assertEquals(5_900L, nextSessionLyricStart(sampleLyrics, 0, 300L))
        assertEquals(10_200L, nextSessionLyricStart(sampleLyrics, 2, 0L))
        assertNull(nextSessionLyricStart(sampleLyrics, 3, 0L))
        assertNull(nextSessionLyricStart(sampleLyrics.copy(synchronized = false), -1, 0L))
    }

    @Test
    fun `honorLrc formats timestamps without trailing newline and sanitizes line breaks`() {
        val lyrics = Lyrics(
            songId = "song-2",
            offset = 0L,
            synchronized = true,
            lines = listOf(
                LyricLine(start = 100L, end = 2_000L, text = "Intro line"),
                LyricLine(start = 2_000L, end = 3_000L, text = "\t"),
                LyricLine(start = 65_439L, end = 70_000L, text = "Line A\r\nLine B"),
                LyricLine(start = null, end = null, text = "Untimed"),
            ),
        )
        assertEquals("[00:00.00]Intro line\n[01:05.13]Line A  Line B", honorLrc(lyrics, 300L))
        assertNull(honorLrc(lyrics.copy(synchronized = false), 0L))
        assertNull(honorLrc(Lyrics(songId = "empty", synchronized = true, lines = listOf(LyricLine(0L, 1L, " "))), 0L))
    }

    @Test
    fun `honorLyricsPayload encodes type songId and lyric`() {
        val json = JSONObject(honorLyricsPayload(HonorLyricType.LRC, "mid-123", "[00:01.00]Hello"))
        assertEquals(HonorLyricType.LRC, json.getInt("type"))
        assertEquals("mid-123", json.getString("songId"))
        assertEquals("[00:01.00]Hello", json.getString("lyric"))

        val loading = JSONObject(honorLyricsPayload(HonorLyricType.LOADING, "mid-123"))
        assertEquals(HonorLyricType.LOADING, loading.getInt("type"))
        assertEquals("mid-123", loading.getString("songId"))
        assertEquals("", loading.getString("lyric"))
    }

    @Test
    fun `sessionSongSubtitle joins non-blank title and artist`() {
        assertEquals("Song · Artist", sessionSongSubtitle("Song", "Artist"))
        assertEquals("Song", sessionSongSubtitle("Song", "  "))
        assertEquals("Artist", sessionSongSubtitle(null, "Artist"))
        assertEquals("", sessionSongSubtitle("", null))
    }
}
