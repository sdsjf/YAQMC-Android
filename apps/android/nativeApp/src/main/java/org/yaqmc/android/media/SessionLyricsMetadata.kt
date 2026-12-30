package org.yaqmc.android.media

import android.os.Bundle
import androidx.media3.common.SimpleBasePlayer.MediaItemData
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject
import org.yaqmc.android.nativeui.Lyrics

/**
 * Lyric decoration for the current MediaSession item.
 *
 * [line] replaces the session title (the title slot is what Honor's capsule, media cards and car
 * Bluetooth head units display). [honorLyrics] is the MagicOS 11 music lock screen payload for
 * `android.honor.media.metadata.LYRICS_WHOLE`.
 */
internal data class SessionLyric(
    val mediaId: String,
    val line: String? = null,
    val honorLyrics: String? = null,
)

internal const val HONOR_LYRICS_WHOLE_KEY = "android.honor.media.metadata.LYRICS_WHOLE"

internal object HonorLyricType {
    const val NONE = 0
    const val LOADING = 1
    const val LRC = 2
}

/** Decorates only the session projection; Core's canonical queue is never modified. */
@UnstableApi
internal fun withSessionLyric(items: List<MediaItemData>, index: Int, lyric: SessionLyric?): List<MediaItemData> {
    if (lyric == null) return items
    val line = lyric.line?.takeIf(String::isNotBlank)
    if (line == null && lyric.honorLyrics == null) return items
    val item = items.getOrNull(index) ?: return items
    if (item.mediaItem.mediaId != lyric.mediaId) return items
    val canonical = item.mediaMetadata ?: item.mediaItem.mediaMetadata
    val builder = canonical.buildUpon()
    if (line != null) {
        val song = sessionSongSubtitle(canonical.title, canonical.artist)
        builder.setTitle(line).setDisplayTitle(line)
        if (song.isNotEmpty()) builder.setArtist(song).setSubtitle(song)
    }
    lyric.honorLyrics?.let { payload ->
        builder.setExtras(Bundle().apply { putString(HONOR_LYRICS_WHOLE_KEY, payload) })
        // Media3 ignores extras in MediaMetadata.equals(), so an extras-only change would never be
        // republished to the platform session. Station is compared but not exported to it.
        builder.setStation("yaqmc-lyrics:${payload.length}:${payload.hashCode()}")
    }
    val metadata = builder.build()
    // AOSP Bluetooth waits for the active queue item and session title/artist to match.
    val projected = item.buildUpon()
        .setMediaItem(item.mediaItem.buildUpon().setMediaMetadata(metadata).build())
        .setMediaMetadata(metadata)
        .build()
    return items.toMutableList().also { it[index] = projected }
}

internal fun sessionSongSubtitle(title: CharSequence?, artist: CharSequence?): String =
    listOfNotNull(title, artist).filter { it.isNotBlank() }.joinToString(" · ")

/** The last started, non-blank line; it stays visible through instrumental gaps until the next one. */
internal fun sessionLyricLineIndex(lyrics: Lyrics, positionMs: Long, adjustmentMs: Long): Int {
    if (!lyrics.synchronized) return -1
    val time = lyrics.time(positionMs, adjustmentMs)
    var result = -1
    for ((index, line) in lyrics.lines.withIndex()) {
        val start = line.start ?: continue
        if (start > time) break
        if (line.text.isNotBlank()) result = index
    }
    return result
}

/** Media position at which the line after [index] starts, or null when there is none. */
internal fun nextSessionLyricStart(lyrics: Lyrics, index: Int, adjustmentMs: Long): Long? {
    if (!lyrics.synchronized) return null
    for (next in (index + 1) until lyrics.lines.size) {
        val line = lyrics.lines[next]
        val start = line.start ?: continue
        if (line.text.isBlank()) continue
        return start + lyrics.offset - adjustmentMs
    }
    return null
}

internal fun honorLyricsPayload(type: Int, mediaId: String, lyric: String = ""): String =
    JSONObject().put("type", type).put("songId", mediaId).put("lyric", lyric).toString()

/** Line-synchronized LRC in media time, as documented for MagicOS 11 music lock screen. */
internal fun honorLrc(lyrics: Lyrics, adjustmentMs: Long): String? {
    if (!lyrics.synchronized) return null
    val builder = StringBuilder()
    for (line in lyrics.lines) {
        val start = line.start ?: continue
        val text = line.text.replace('\r', ' ').replace('\n', ' ').trim()
        if (text.isEmpty()) continue
        if (builder.isNotEmpty()) builder.append('\n')
        val media = (start + lyrics.offset - adjustmentMs).coerceAtLeast(0L)
        val minutes = media / 60_000
        val seconds = (media / 1_000) % 60
        val centis = (media % 1_000) / 10
        builder.append('[')
            .append(minutes.toString().padStart(2, '0')).append(':')
            .append(seconds.toString().padStart(2, '0')).append('.')
            .append(centis.toString().padStart(2, '0')).append(']')
            .append(text)
    }
    return builder.toString().takeIf { it.isNotEmpty() }
}
