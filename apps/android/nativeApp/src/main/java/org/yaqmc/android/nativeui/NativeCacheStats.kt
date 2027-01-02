package org.yaqmc.android.nativeui

import java.io.File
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

/** Access-order LRU page cache that prefers evicting non-home entries when full. */
internal class NativePageCache(private val maxEntries: Int = 12) {
    private val map = LinkedHashMap<NativeRoute, Pair<CatalogPage, Int>>(16, 0.75f, true)

    val size: Int get() = map.size

    operator fun get(key: NativeRoute): Pair<CatalogPage, Int>? = map[key]

    operator fun set(key: NativeRoute, value: Pair<CatalogPage, Int>) {
        map[key] = value
        trim()
    }

    fun putIfAbsent(key: NativeRoute, value: Pair<CatalogPage, Int>) {
        if (!map.containsKey(key)) {
            map[key] = value
            trim()
        }
    }

    fun remove(key: NativeRoute): Pair<CatalogPage, Int>? = map.remove(key)

    fun invalidateWhere(predicate: (NativeRoute) -> Boolean) {
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next().key)) {
                iterator.remove()
            }
        }
    }

    fun clear() {
        map.clear()
    }

    private fun trim() {
        while (map.size > maxEntries) {
            val victim = map.keys.firstOrNull { it.kind != "home" } ?: map.keys.firstOrNull() ?: break
            map.remove(victim)
        }
    }
}

/** Deletes leftover temporary exports/archives in cacheDir subdirectories without removing an active file. */
internal fun clearAndroidTempCaches(cacheDir: File, keepFile: File? = null): Int {
    val keepCanonical = runCatching { keepFile?.canonicalFile }.getOrNull()
    var deleted = 0
    for (dirName in listOf("diagnostics", "diagnostic-uploads", "statistics")) {
        val directory = File(cacheDir, dirName)
        if (!directory.isDirectory) continue
        val files = directory.listFiles() ?: continue
        for (file in files) {
            if (!file.isFile) continue
            val canonical = runCatching { file.canonicalFile }.getOrNull()
            if (keepCanonical != null && canonical == keepCanonical) continue
            if (file.delete()) deleted++
        }
    }
    return deleted
}
