package org.yaqmc.android.nativeui

import org.json.JSONObject

/** Direct projection of app_cache_stats. */
internal data class NativeCacheStats(
    val totalBytes: Long, val mediaBytes: Long, val artworkBytes: Long,
    val mediaEntries: Long, val artworkEntries: Long,
    val metadataEntries: Long, val lyricEntries: Long,
    val mediaLimitBytes: Long, val artworkLimitBytes: Long,
) {
    companion object {
        fun parse(value: JSONObject): NativeCacheStats {
            fun count(key: String) = value.optLong(key).coerceAtLeast(0)
            return NativeCacheStats(
                count("totalBytes"), count("mediaBytes"), count("artworkBytes"),
                count("mediaEntries"), count("artworkEntries"),
                count("metadataEntries"), count("lyricEntries"),
                count("mediaLimitBytes"), count("artworkLimitBytes"),
            )
        }
    }
}

internal val MEDIA_CACHE_LIMIT_OPTIONS: List<Long> = listOf(
    256L * 1024 * 1024,
    512L * 1024 * 1024,
    1024L * 1024 * 1024,
    2L * 1024 * 1024 * 1024,
    4L * 1024 * 1024 * 1024,
    0L,
)

internal fun readableCacheLimit(bytes: Long, unlimitedLabel: String): String =
    if (bytes == 0L) unlimitedLabel else readableBytes(bytes)
