package org.yaqmc.android.core

import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.yaqmc.android.nativeui.Lyrics
import org.yaqmc.android.nativeui.NativeModels

internal data class LyricsCacheKey(
    val providerId: String,
    val profileId: String,
    val songId: String,
)

/**
 * Process-wide LRU lyrics cache with single-flight in-flight deduplication so UI, Lyricon, and
 * SessionLyrics share one `provider_lyrics` RPC per track switch.
 */
internal class SharedLyricsCache(private val maxEntries: Int = 16) {
    private val lock = Any()
    private val entries = object : LinkedHashMap<LyricsCacheKey, Lyrics>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LyricsCacheKey, Lyrics>?): Boolean =
            size > maxEntries
    }
    private val inFlight = mutableMapOf<LyricsCacheKey, MutableList<(Lyrics?) -> Unit>>()

    fun getOrFetch(
        key: LyricsCacheKey,
        fetcher: (onDone: (Lyrics?) -> Unit) -> Unit,
        onResult: (Lyrics?) -> Unit,
    ): () -> Unit {
        var shouldStart = false
        val cached: Lyrics?
        synchronized(lock) {
            cached = entries[key]
            if (cached == null) {
                val waiters = inFlight[key]
                if (waiters != null) {
                    waiters += onResult
                } else {
                    inFlight[key] = mutableListOf(onResult)
                    shouldStart = true
                }
            }
        }
        if (cached != null) {
            onResult(cached)
            return {}
        }
        if (shouldStart) {
            try {
                fetcher { result -> complete(key, result) }
            } catch (_: Throwable) {
                complete(key, null)
            }
        }
        return {
            synchronized(lock) {
                inFlight[key]?.remove(onResult)
            }
        }
    }

    suspend fun getOrFetchSuspend(
        key: LyricsCacheKey,
        fetcher: suspend () -> Lyrics?,
    ): Lyrics? {
        var shouldStart = false
        val cached: Lyrics?
        synchronized(lock) {
            cached = entries[key]
        }
        if (cached != null) return cached

        return suspendCancellableCoroutine { continuation ->
            val waiter: (Lyrics?) -> Unit = { result ->
                if (continuation.isActive) continuation.resume(result)
            }
            synchronized(lock) {
                val hit = entries[key]
                if (hit != null) {
                    if (continuation.isActive) continuation.resume(hit)
                    return@suspendCancellableCoroutine
                }
                val waiters = inFlight[key]
                if (waiters != null) {
                    waiters += waiter
                } else {
                    inFlight[key] = mutableListOf(waiter)
                    shouldStart = true
                }
            }
            continuation.invokeOnCancellation {
                synchronized(lock) {
                    inFlight[key]?.remove(waiter)
                }
            }
            if (shouldStart) {
                sharedScope.launch {
                    var result: Lyrics? = null
                    try {
                        result = fetcher()
                    } catch (cancelled: CancellationException) {
                        complete(key, null)
                        throw cancelled
                    } catch (_: Throwable) {
                        result = null
                    }
                    complete(key, result)
                }
            }
        }
    }

    private fun complete(key: LyricsCacheKey, result: Lyrics?) {
        val waiters: List<(Lyrics?) -> Unit>
        synchronized(lock) {
            if (result != null) {
                entries[key] = result
            }
            waiters = inFlight.remove(key)?.toList().orEmpty()
        }
        for (waiter in waiters) {
            waiter(result)
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    companion object {
        private val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val shared = SharedLyricsCache()
    }
}

internal fun fetchLyricsViaCore(key: LyricsCacheKey, onDone: (Lyrics?) -> Unit) {
    val params = JSONObject()
        .put("providerId", key.providerId)
        .put("profileId", key.profileId)
        .put("id", key.songId)
        .toString()
    try {
        CoreManager.invoke(
            method = "provider_lyrics",
            paramsJson = params,
            onResponse = { response ->
                val model = runCatching {
                    JSONObject(response).takeIf { it.optBoolean("ok") }
                        ?.optJSONObject("result")
                        ?.let(NativeModels::lyrics)
                }.getOrNull()
                onDone(model)
            },
        )
    } catch (_: Throwable) {
        onDone(null)
    }
}
