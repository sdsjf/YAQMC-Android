package org.yaqmc.android.media

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.nativeui.Lyrics
import org.yaqmc.android.nativeui.NativeLyricPreferences
import org.yaqmc.android.nativeui.NativeModels
import org.yaqmc.android.nativeui.NativePreferenceStore
import org.yaqmc.android.nativeui.text

/**
 * Publishes lyrics through the standard MediaSession instead of an overlay or Xposed module.
 *
 * - Title mode (opt-in): the session title becomes the current lyric line and the song moves to the
 *   artist line. Honor's Dynamic Capsule, media cards and car Bluetooth head units all render the
 *   title slot, so this is how they show lyrics (same approach as "车载蓝牙歌词" in other players).
 * - MagicOS 11 music lock screen (automatic when the system advertises it): the whole LRC is attached
 *   as `android.honor.media.metadata.LYRICS_WHOLE`, leaving the title untouched.
 *
 * Runs on the main looper, which is also [CorePlayer]'s application looper.
 */
internal class SessionLyricsOutput(
    context: Context,
    private val preferences: SharedPreferences,
    private val sink: (SessionLyric?) -> Unit,
) : CoreManager.Callback {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lyricsRequestSerial = AtomicLong()
    private var subscribed = false
    private var titleEnabled = false
    private var honorEnabled = false
    private var adjustmentMs = readAdjustment()

    private var activeTrackKey: String? = null
    private var activeMediaId: String? = null
    private var activeLyrics: Lyrics? = null
    private var lyricsState = HonorLyricType.LOADING
    private var playing = false
    private var lastPosition = 0L
    private var lastPositionAt = 0L

    private var lastSent: SessionLyric? = null
    private var lastSentAt = 0L
    private var pendingSend: Runnable? = null
    private var lineSwitch: Runnable? = null

    fun refreshSettings() {
        titleEnabled = NativePreferenceStore.readSessionLyricsEnabled(preferences)
        honorEnabled = honorMusicLockScreenAvailable()
        adjustmentMs = readAdjustment()
        val shouldSubscribe = titleEnabled || honorEnabled
        log("settings title=$titleEnabled honorLockScreen=$honorEnabled")
        if (shouldSubscribe && !subscribed) {
            subscribed = true
            CoreManager.addCallback(this)
            requestSnapshot()
        } else if (!shouldSubscribe && subscribed) {
            subscribed = false
            CoreManager.removeCallback(this)
            reset()
        }
        if (subscribed) publish()
    }

    fun onLyricPreferencesChanged() {
        adjustmentMs = readAdjustment()
        if (subscribed) publish()
    }

    fun release() {
        if (subscribed) CoreManager.removeCallback(this)
        subscribed = false
        reset()
        main.removeCallbacksAndMessages(null)
    }

    override fun onCoreResponse(id: Long, json: String) = Unit

    override fun onCoreEvent(sequence: Long, channel: String, json: String) {
        if (channel != "player://snapshot") return
        val snapshot = runCatching { JSONObject(json) }.getOrNull() ?: return
        main.post { if (subscribed) handleSnapshot(snapshot) }
    }

    private fun requestSnapshot() {
        runCatching {
            CoreManager.invoke("player_snapshot", "{}", onResponse = { json ->
                val result = runCatching { JSONObject(json).optJSONObject("result") }.getOrNull()
                if (result != null) main.post { if (subscribed) handleSnapshot(result) }
            })
        }
    }

    private fun reset() {
        cancelLineSwitch()
        pendingSend?.let(main::removeCallbacks)
        pendingSend = null
        activeTrackKey = null
        activeMediaId = null
        activeLyrics = null
        lyricsRequestSerial.incrementAndGet()
        lastSent = null
        sink(null)
    }

    private fun handleSnapshot(snapshot: JSONObject) {
        val queue = snapshot.optJSONArray("queue")
        val index = queue?.let { currentIndex(snapshot, it) } ?: -1
        val track = queue?.optJSONObject(index)
        val phase = snapshot.text("playbackState", "idle")
        playing = phase == "playing"
        lastPosition = currentPosition(snapshot)
        lastPositionAt = SystemClock.elapsedRealtime()
        if (track == null) {
            if (activeTrackKey != null) {
                activeTrackKey = null
                activeMediaId = null
                activeLyrics = null
                lyricsRequestSerial.incrementAndGet()
            }
            publish()
            return
        }
        val providerJson = track.optJSONObject("provider")
        val providerId = providerJson?.text("providerId", "qqmusic") ?: "qqmusic"
        val profileId = providerJson?.text("profileId", "default") ?: "default"
        val id = track.text("id")
        // Must match CorePlayer's MediaItem.mediaId.
        val mediaId = track.optString("id", "queue-$index")
        val key = "$providerId\u0000$profileId\u0000$id"
        if (key != activeTrackKey) {
            activeTrackKey = key
            activeMediaId = mediaId
            activeLyrics = null
            lyricsState = HonorLyricType.LOADING
            val serial = lyricsRequestSerial.incrementAndGet()
            if (id.isEmpty()) lyricsState = HonorLyricType.NONE else requestLyrics(providerId, profileId, id, serial)
        }
        publish()
    }

    private fun requestLyrics(providerId: String, profileId: String, id: String, serial: Long) {
        runCatching {
            CoreManager.invoke(
                "provider_lyrics",
                JSONObject().put("providerId", providerId).put("profileId", profileId).put("id", id).toString(),
                onResponse = { response ->
                    val model = runCatching {
                        JSONObject(response).takeIf { it.optBoolean("ok") }?.optJSONObject("result")
                            ?.let(NativeModels::lyrics)
                    }.getOrNull()
                    main.post {
                        if (!subscribed || serial != lyricsRequestSerial.get()) return@post
                        activeLyrics = model
                        lyricsState = if (model != null && model.synchronized && model.lines.any { it.start != null }) {
                            HonorLyricType.LRC
                        } else {
                            HonorLyricType.NONE
                        }
                        log("lyrics id=$id lines=${model?.lines?.size ?: 0} synced=${model?.synchronized}")
                        publish()
                    }
                },
            )
        }.onFailure {
            lyricsState = HonorLyricType.NONE
        }
    }

    /** Recomputes the projection, sends it (throttled) and schedules the next line change. */
    private fun publish() {
        cancelLineSwitch()
        val mediaId = activeMediaId
        if (mediaId == null) {
            send(null, immediate = true)
            return
        }
        val lyrics = activeLyrics
        val position = estimatedPosition()
        var line: String? = null
        if (titleEnabled && lyrics != null) {
            val index = sessionLyricLineIndex(lyrics, position, adjustmentMs)
            line = lyrics.lines.getOrNull(index)?.text?.trim()?.takeIf(String::isNotEmpty)
            if (playing) {
                nextSessionLyricStart(lyrics, index, adjustmentMs)?.let { nextStart ->
                    val delay = (nextStart - position).coerceAtLeast(50L)
                    val switch = Runnable { lineSwitch = null; if (subscribed) publish() }
                    lineSwitch = switch
                    main.postDelayed(switch, delay)
                }
            }
        }
        val honor = if (honorEnabled) {
            val lrc = lyrics?.takeIf { lyricsState == HonorLyricType.LRC }?.let { honorLrc(it, adjustmentMs) }
            when {
                lrc != null -> honorLyricsPayload(HonorLyricType.LRC, mediaId, lrc)
                lyricsState == HonorLyricType.LOADING -> honorLyricsPayload(HonorLyricType.LOADING, mediaId)
                else -> honorLyricsPayload(HonorLyricType.NONE, mediaId)
            }
        } else null
        val value = SessionLyric(mediaId, line, honor).takeIf { line != null || honor != null }
        // Song changes, first lyric appearance, honor payload transitions, and restoring the canonical title are never delayed.
        val immediate = value == null ||
            lastSent?.mediaId != value.mediaId ||
            value.line == null ||
            lastSent?.line == null ||
            lastSent?.honorLyrics != value.honorLyrics
        send(value, immediate)
    }

    private fun send(value: SessionLyric?, immediate: Boolean) {
        if (value == lastSent) {
            pendingSend?.let(main::removeCallbacks)
            pendingSend = null
            return
        }
        pendingSend?.let(main::removeCallbacks)
        pendingSend = null
        val wait = MIN_UPDATE_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastSentAt)
        val action = Runnable {
            pendingSend = null
            lastSent = value
            lastSentAt = SystemClock.elapsedRealtime()
            sink(value)
        }
        if (immediate || wait <= 0) action.run() else {
            pendingSend = action
            main.postDelayed(action, wait)
        }
    }

    private fun cancelLineSwitch() {
        lineSwitch?.let(main::removeCallbacks)
        lineSwitch = null
    }

    private fun estimatedPosition(): Long {
        val backend = CoreManager.audioBackend
        if (playing && backend != null && backend.isPlaying && activeMediaId != null) {
            return backend.currentPositionForUiMs()
        }
        return if (playing) lastPosition + (SystemClock.elapsedRealtime() - lastPositionAt) else lastPosition
    }

    private fun currentPosition(snapshot: JSONObject): Long {
        val backend = CoreManager.audioBackend
        return if (playing && backend != null && backend.isPlaying) {
            backend.currentPositionForUiMs()
        } else {
            snapshot.optLong("positionMs").coerceAtLeast(0L)
        }
    }

    private fun currentIndex(snapshot: JSONObject, queue: JSONArray): Int {
        val count = queue.length()
        val entries = snapshot.optJSONArray("queueEntries")
        val currentId = snapshot.text("currentQueueEntryId")
        if (entries != null && currentId.isNotEmpty()) {
            for (index in 0 until minOf(entries.length(), count)) {
                if (entries.optJSONObject(index)?.text("id") == currentId) return index
            }
        }
        val index = if (snapshot.isNull("currentIndex")) -1 else snapshot.optInt("currentIndex", -1)
        return index.takeIf { it in 0 until count } ?: -1
    }

    private fun readAdjustment(): Long = NativeLyricPreferences.decode(
        runCatching { preferences.getString("lyrics", null) }.getOrNull(),
    ).timingOffsetMs

    private fun honorMusicLockScreenAvailable(): Boolean = runCatching {
        val value = Settings.System.getString(appContext.contentResolver, HONOR_MUSIC_LOCK_SCREEN_AVAILABLE)
        value.equals("true", ignoreCase = true) || value == "1"
    }.getOrDefault(false)

    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "YAQMCSessionLyrics"
        const val HONOR_MUSIC_LOCK_SCREEN_AVAILABLE = "com_honor_music_lock_screen_available"
        /** Keeps metadata/notification churn bounded for fast lines. */
        const val MIN_UPDATE_INTERVAL_MS = 500L
    }
}
