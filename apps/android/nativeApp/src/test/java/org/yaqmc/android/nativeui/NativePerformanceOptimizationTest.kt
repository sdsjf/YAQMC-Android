package org.yaqmc.android.nativeui

import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePerformanceOptimizationTest {
    private fun track(id: String, title: String = "Track $id", favorite: Boolean = false) = Track(
        JSONObject()
            .put("id", id)
            .put("title", title)
            .put("durationMs", 180_000L)
            .put("isFavorite", favorite)
            .put("provider", JSONObject().put("providerId", "qqmusic").put("profileId", "default").put("trackId", id))
            .put("artists", JSONArray().put(JSONObject().put("id", "a1").put("name", "Artist")))
            .put("album", JSONObject().put("id", "al1").put("title", "Album"))
            .put("unavailableQualities", JSONArray().put("master")),
    )

    @Test fun playerStateUpcomingFiltersCurrentDeduplicatesAndCachesOnLargeQueue() {
        val count = 500
        val queue = List(count) { track("t$it") }
        val entryIds = List(count) { "e$it" }
        val upcomingIds = buildList {
            add("e0") // current, must be excluded
            addAll(entryIds.reversed())
            add("e1") // duplicate
        }
        val state = PlayerState(
            queue = queue,
            entryIds = entryIds,
            currentIndex = 0,
            position = 12_345L,
            sampledAt = 999L,
            upcomingIds = upcomingIds,
        )
        val first = state.upcoming
        val second = state.upcoming
        assertTrue(first === second)
        assertEquals(count - 1, first.size)
        assertFalse(first.any { it.id == "e0" })
        assertEquals("e499", first.first().id)
        assertEquals("e1", first.last().id)

        val stripped = state.withoutTick()
        assertEquals(0L, stripped.position)
        assertEquals(0L, stripped.sampledAt)
        assertEquals(stripped, state.copy(position = 55_000L, sampledAt = 1234L).withoutTick())
    }

    @Test fun lyricsActiveIndexBinarySearchMatchesLinearScanAcrossEdgeCases() {
        fun linearActiveIndex(lyrics: Lyrics, pos: Long, adj: Long = 0L): Int {
            if (!lyrics.synchronized) return -1
            val time = lyrics.time(pos, adj)
            return lyrics.lines.indices.firstOrNull { index ->
                lyrics.lines[index].start?.let { time >= it && time < lyrics.end(index) } == true
            } ?: -1
        }

        val monotonic = Lyrics(
            songId = "mono",
            offset = 100L,
            lines = listOf(
                LyricLine(null, null, "header"),
                LyricLine(0, 1000, "a"),
                LyricLine(1000, 1000, "zero-len"),
                LyricLine(1000, 2000, "b"),
                LyricLine(3000, 4000, "c-after-gap"),
                LyricLine(4000, null, "d-open-end"),
            ),
        )
        for (pos in listOf(-500L, 0L, 99L, 100L, 1099L, 1100L, 2099L, 2500L, 3100L, 4100L, 10_000L)) {
            assertEquals("pos=$pos", linearActiveIndex(monotonic, pos, 50L), monotonic.activeIndex(pos, 50L))
        }

        val duplicateStarts = Lyrics(
            songId = "dup",
            lines = listOf(
                LyricLine(1000, 2000, "first"),
                LyricLine(1000, 2000, "second"),
                LyricLine(2000, 3000, "third"),
            ),
        )
        for (pos in listOf(0L, 1000L, 1500L, 2000L, 3000L)) {
            assertEquals("dup pos=$pos", linearActiveIndex(duplicateStarts, pos), duplicateStarts.activeIndex(pos))
        }

        val overlapping = Lyrics(
            songId = "overlap",
            lines = listOf(
                LyricLine(1000, 3000, "a"),
                LyricLine(2000, 4000, "b"),
                LyricLine(1500, 2500, "out-of-order"),
            ),
        )
        for (pos in listOf(500L, 1000L, 1800L, 2500L, 3500L, 4500L)) {
            assertEquals("overlap pos=$pos", linearActiveIndex(overlapping, pos), overlapping.activeIndex(pos))
        }
    }

    @Test fun trackCatalogItemAndAccountUiUseContentEquality() {
        val t1 = track("1")
        val t2 = track("1")
        val t3 = track("1", favorite = true)
        assertEquals(t1, t2)
        assertEquals(t1.hashCode(), t2.hashCode())
        assertNotEquals(t1, t3)

        val c1 = CatalogItem("playlist", JSONObject().put("id", "p1").put("title", "Mix").put("ownership", "owned").put("capabilities", JSONObject().put("canRename", true)))
        val c2 = CatalogItem("playlist", JSONObject().put("id", "p1").put("title", "Mix").put("ownership", "owned").put("capabilities", JSONObject().put("canRename", true)))
        val c3 = CatalogItem("playlist", JSONObject().put("id", "p1").put("title", "Mix").put("ownership", "collected").put("capabilities", JSONObject().put("canRename", false)))
        assertEquals(c1, c2)
        assertEquals(c1.hashCode(), c2.hashCode())
        assertNotEquals(c1, c3)

        val a1 = AccountUi(state = "authenticated", nickname = "u", entitlement = JSONObject().put("tier", "super-vip"), capabilities = JSONObject().put("favoriteWrite", true))
        val a2 = AccountUi(state = "authenticated", nickname = "u", entitlement = JSONObject().put("tier", "super-vip"), capabilities = JSONObject().put("favoriteWrite", true))
        val a3 = AccountUi(state = "authenticated", nickname = "u", entitlement = JSONObject().put("tier", "free"), capabilities = JSONObject().put("favoriteWrite", true))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
        assertNotEquals(a1, a3)
    }

    @Test fun nativePageCachePromotesOnReadProtectsHomeAndInvalidatesSelectively() {
        val cache = NativePageCache(maxEntries = 3)
        val home = NativeRoute("home")
        val fav = NativeRoute("favorites")
        val pl1 = NativeRoute("playlist", id = "1")
        val pl2 = NativeRoute("playlist", id = "2")
        val sample = CatalogPage(NativeText("p")) to 1

        cache[home] = sample
        cache[fav] = sample
        cache[pl1] = sample
        // Access fav so pl1 is least-recently-used.
        assertNotNull(cache[fav])
        // Adding pl2 must evict pl1, keeping home and fav.
        cache[pl2] = sample
        assertNotNull(cache[home])
        assertNotNull(cache[fav])
        assertNull(cache[pl1])
        assertNotNull(cache[pl2])

        cache.invalidateWhere { it.kind == "favorites" }
        assertNull(cache[fav])
        assertNotNull(cache[home])
        assertNotNull(cache[pl2])
    }

    @Test fun clearAndroidTempCachesRemovesStaleFilesAndPreservesActiveUpload() {
        val root = Files.createTempDirectory("yaqmc-cache-test").toFile()
        try {
            val diagDir = root.resolve("diagnostics").apply { mkdirs() }
            val uploadDir = root.resolve("diagnostic-uploads").apply { mkdirs() }
            val statsDir = root.resolve("statistics").apply { mkdirs() }
            val oldZip = diagDir.resolve("old.zip").apply { writeText("diag") }
            val activeUpload = uploadDir.resolve("active.zip").apply { writeText("active") }
            val staleUpload = uploadDir.resolve("stale.zip").apply { writeText("stale") }
            val statsCsv = statsDir.resolve("stats.csv").apply { writeText("a,b") }

            val deleted = clearAndroidTempCaches(root, keepFile = activeUpload)
            assertEquals(3, deleted)
            assertFalse(oldZip.exists())
            assertFalse(staleUpload.exists())
            assertFalse(statsCsv.exists())
            assertTrue(activeUpload.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
