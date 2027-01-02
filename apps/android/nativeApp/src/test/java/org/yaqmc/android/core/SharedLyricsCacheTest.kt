package org.yaqmc.android.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.yaqmc.android.nativeui.LyricLine
import org.yaqmc.android.nativeui.Lyrics

class SharedLyricsCacheTest {
    private fun lyrics(id: String) = Lyrics(
        songId = id,
        lines = listOf(LyricLine(0, 1000, "line-$id")),
    )

    @Test fun singleFlightDeduplicatesConcurrentCallbackFetches() {
        val cache = SharedLyricsCache(maxEntries = 4)
        val key = LyricsCacheKey("qqmusic", "default", "s1")
        var fetchCalls = 0
        var completeFetch: ((Lyrics?) -> Unit)? = null
        val results = mutableListOf<Lyrics?>()

        cache.getOrFetch(key, fetcher = { done -> fetchCalls++; completeFetch = done }, onResult = { results += it })
        cache.getOrFetch(key, fetcher = { done -> fetchCalls++; completeFetch = done }, onResult = { results += it })

        assertEquals(1, fetchCalls)
        val expected = lyrics("s1")
        completeFetch!!.invoke(expected)
        assertEquals(listOf(expected, expected), results)

        // Subsequent hit serves from cache immediately without fetching again.
        cache.getOrFetch(key, fetcher = { fetchCalls++ }, onResult = { results += it })
        assertEquals(1, fetchCalls)
        assertEquals(3, results.size)
        assertSame(expected, results[2])
    }

    @Test fun failureClearsInFlightSoSubsequentAttemptRetries() {
        val cache = SharedLyricsCache(maxEntries = 4)
        val key = LyricsCacheKey("qqmusic", "default", "fail")
        var attempts = 0
        var firstResult: Lyrics? = lyrics("sentinel")

        cache.getOrFetch(key, fetcher = { attempts++; throw IllegalStateException("boom") }, onResult = { firstResult = it })
        assertNull(firstResult)
        assertEquals(1, attempts)

        var secondResult: Lyrics? = null
        val recovered = lyrics("ok")
        cache.getOrFetch(key, fetcher = { done -> attempts++; done(recovered) }, onResult = { secondResult = it })
        assertEquals(2, attempts)
        assertEquals(recovered, secondResult)
    }

    @Test fun lruEvictsLeastRecentlyUsedEntry() {
        val cache = SharedLyricsCache(maxEntries = 2)
        val k1 = LyricsCacheKey("qqmusic", "default", "1")
        val k2 = LyricsCacheKey("qqmusic", "default", "2")
        val k3 = LyricsCacheKey("qqmusic", "default", "3")
        var fetches = 0

        cache.getOrFetch(k1, { done -> fetches++; done(lyrics("1")) }, {})
        cache.getOrFetch(k2, { done -> fetches++; done(lyrics("2")) }, {})
        // Promote k1 so k2 becomes the LRU victim.
        cache.getOrFetch(k1, { done -> fetches++; done(lyrics("1")) }, {})
        assertEquals(2, fetches)

        cache.getOrFetch(k3, { done -> fetches++; done(lyrics("3")) }, {})
        assertEquals(3, fetches)

        // k1 should still be cached, k2 should have been evicted.
        cache.getOrFetch(k1, { done -> fetches++; done(lyrics("1")) }, {})
        assertEquals(3, fetches)
        cache.getOrFetch(k2, { done -> fetches++; done(lyrics("2")) }, {})
        assertEquals(4, fetches)
    }

    @Test fun cancellingOneSuspendWaiterDoesNotAbortOtherWaiter() = runBlocking {
        val cache = SharedLyricsCache(maxEntries = 4)
        val key = LyricsCacheKey("qqmusic", "default", "shared")
        val gate = CompletableDeferred<Lyrics?>()
        var fetches = 0

        val first = async { cache.getOrFetchSuspend(key) { fetches++; gate.await() } }
        val second = async { cache.getOrFetchSuspend(key) { fetches++; gate.await() } }
        delay(20)
        first.cancel()
        val expected = lyrics("shared")
        gate.complete(expected)

        assertEquals(expected, second.await())
        assertEquals(1, fetches)
    }
}
