package org.yaqmc.android.media

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.net.URI
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager
import org.yaqmc.android.core.CorePlayerSnapshotBus
import org.yaqmc.android.core.ParsedPlayerSnapshot

internal const val CORE_PLAYER_SEEK_INVALIDATE_THRESHOLD_MS = 1_500L

internal fun shouldInvalidateCorePlayerState(
    hasPublishedState: Boolean,
    playlistChanged: Boolean,
    indexChanged: Boolean,
    durationChanged: Boolean,
    shuffleChanged: Boolean,
    repeatChanged: Boolean,
    volumeChanged: Boolean,
    phaseChanged: Boolean,
    projectionChanged: Boolean,
    errorChanged: Boolean,
    nextPositionMs: Long,
    expectedPositionMs: Long,
): Boolean {
    if (!hasPublishedState) return true
    if (playlistChanged || indexChanged || durationChanged || shuffleChanged ||
        repeatChanged || volumeChanged || phaseChanged || projectionChanged || errorChanged
    ) {
        return true
    }
    return abs(nextPositionMs - expectedPositionMs) >= CORE_PLAYER_SEEK_INVALIDATE_THRESHOLD_MS
}

/** Media3 Player facade. Rust Core remains the only playback engine and clock. */
@OptIn(UnstableApi::class)
class CorePlayer(
    looper: Looper,
    private val beforePlay: () -> Boolean,
    private val onUserPause: () -> Unit,
    private val onUserPlay: () -> Unit,
    private val onPlaybackResourcesChanged: (Boolean) -> Unit,
    private val onStopRequested: () -> Unit,
    private val sendCoreRequest: (String, String, (String) -> Unit) -> Unit = { method, params, response ->
        CoreManager.invoke(method, params, onResponse = response)
        Unit
    },
) : SimpleBasePlayer(looper), CoreManager.Callback {
    @Volatile private var positionMs = 0L
    @Volatile private var positionAnchorMs = 0L
    @Volatile private var positionAnchorElapsedMs = 0L
    @Volatile private var durationMs = C.TIME_UNSET
    @Volatile private var currentIndex = C.INDEX_UNSET
    @Volatile private var repeatMode = Player.REPEAT_MODE_OFF
    @Volatile private var shuffle = false
    @Volatile private var volume = 1f
    @Volatile private var playlist: List<MediaItemData> = emptyList()
    @Volatile private var corePhase = CorePlaybackPhase.IDLE
    @Volatile private var projection = projectPlaybackState(corePhase, false)
    @Volatile private var playerError: PlaybackException? = null
    @Volatile private var playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
    @Volatile private var systemPause = false
    /** Opt-in lyric projection for the current item (capsule / car title, Honor lock screen). */
    @Volatile private var sessionLyric: SessionLyric? = null
    private var resourcesHeld = false
    private var hasPublishedState = false
    private var closed = false
    private var cachedQueueSignature = ""
    private var cachedActiveIndex = C.INDEX_UNSET
    private var cachedActiveDuration: Long? = null
    private var cancelReadyWait: (() -> Unit)? = null
    private val handler = Handler(looper)
    private val snapshotListener: (ParsedPlayerSnapshot) -> Unit = ::applyParsedSnapshot

    init {
        CoreManager.addCallback(this, receivePlayerSnapshots = false)
        CorePlayerSnapshotBus.addListener(snapshotListener)
        val initial = runCatching {
            sendCoreRequest("player_snapshot", "{}", ::applyCoreEnvelope)
        }
        if (initial.isFailure && !CoreManager.isReady()) {
            cancelReadyWait = CoreManager.whenReady {
                if (!closed) {
                    runCatching { sendCoreRequest("player_snapshot", "{}", ::applyCoreEnvelope) }
                }
            }
        }
    }

    override fun getState(): State {
        val currentPlaylist = playlist
        val normalizedIndex = currentIndex.takeIf { it in currentPlaylist.indices } ?: C.INDEX_UNSET
        val currentPos = CoreManager.audioBackend?.currentPositionForUiMs() ?: positionMs
        val positionSupplier = if (projection.phase == MediaPlaybackPhase.READY && projection.playWhenReady) {
            PositionSupplier.getExtrapolating(currentPos, 1f)
        } else {
            PositionSupplier.getConstant(currentPos)
        }
        return State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder().addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_STOP,
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                    Player.COMMAND_GET_METADATA,
                    Player.COMMAND_SET_REPEAT_MODE,
                    Player.COMMAND_SET_SHUFFLE_MODE,
                    Player.COMMAND_SET_VOLUME,
                ).build(),
            )
            .setPlaylist(withSessionLyric(currentPlaylist, normalizedIndex, sessionLyric))
            .setPlaybackState(projection.phase.toMedia3State())
            .setPlayWhenReady(projection.playWhenReady, playWhenReadyReason)
            .setIsLoading(projection.loading)
            .setPlayerError(playerError)
            .setCurrentMediaItemIndex(normalizedIndex)
            .setContentPositionMs(positionSupplier)
            .setVolume(volume)
            .setRepeatMode(repeatMode)
            .setShuffleModeEnabled(shuffle)
            .setAudioAttributes(MEDIA_AUDIO_ATTRIBUTES)
            .build()
    }

    // Core owns shuffle traversal and previous-button restart behavior. Media3's adjacent-item
    // placeholder can briefly publish a song that was never selected or played.
    override fun getPlaceholderState(suggestedPlaceholderState: State): State = getState()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) {
            if (!beforePlay()) return failedFuture("Android audio focus was not granted")
            onUserPlay()
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            playerError = null
            setPlaybackIntent(true)
            return invokeCore("player_play")
        }

        val fromSystem = systemPause
        systemPause = false
        if (!fromSystem) onUserPause()
        playWhenReadyReason = if (fromSystem) {
            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
        } else {
            Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
        }
        setPlaybackIntent(false)
        return invokeCore("player_pause")
    }

    override fun handleStop(): ListenableFuture<*> {
        onUserPause()
        playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
        setPlaybackIntent(false)
        return invokeCore("player_stop", onSuccess = onStopRequested)
    }

    fun pauseForSystem() {
        systemPause = true
        pause()
    }

    /** Called before renderer-originated Core play commands cross the JNI boundary. */
    fun noteExternalPlayRequest() {
        handler.post {
            playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
            playerError = null
            setPlaybackIntent(true)
        }
    }

    fun cancelExternalPlayRequest() {
        handler.post {
            if (corePhase != CorePlaybackPhase.PLAYING) setPlaybackIntent(false)
        }
    }

    fun hasPlaybackIntent(): Boolean = projection.playWhenReady

    /** Called on the application looper by [SessionLyricsOutput]; `null` restores canonical metadata. */
    internal fun setSessionLyric(value: SessionLyric?) {
        if (sessionLyric == value) return
        sessionLyric = value
        invalidateState()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> = when (seekCommand) {
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> invokeCore("player_next")
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> invokeCore("player_previous")
        else -> {
            if (positionMs != C.TIME_UNSET) {
                val target = positionMs.coerceAtLeast(0L)
                this.positionMs = target
                positionAnchorMs = target
                positionAnchorElapsedMs = SystemClock.elapsedRealtime()
            }
            hasPublishedState = true
            invalidateState()
            invokeCore("player_seek", JSONObject().put("positionMs", this.positionMs).toString())
        }
    }

    override fun handleSetRepeatMode(mode: Int): ListenableFuture<*> {
        repeatMode = mode
        hasPublishedState = true
        invalidateState()
        return invokeCore("player_set_repeat", JSONObject().put("mode", repeatName(mode)).toString())
    }

    override fun handleSetShuffleModeEnabled(enabled: Boolean): ListenableFuture<*> {
        shuffle = enabled
        hasPublishedState = true
        invalidateState()
        return invokeCore("player_set_shuffle", JSONObject().put("enabled", enabled).toString())
    }

    override fun handleSetVolume(value: Float, volumeOperationType: Int): ListenableFuture<*> {
        volume = value.coerceIn(0f, 1f)
        hasPublishedState = true
        invalidateState()
        return invokeCore("player_set_volume", JSONObject().put("volume", volume).toString())
    }

    fun close() {
        closed = true
        cancelReadyWait?.invoke()
        cancelReadyWait = null
        CorePlayerSnapshotBus.removeListener(snapshotListener)
        CoreManager.removeCallback(this)
    }

    override fun onCoreResponse(id: Long, json: String) = Unit

    override fun onCoreEvent(sequence: Long, channel: String, json: String) {
        if (channel == "player://snapshot") applySnapshot(json)
        // Expiry during a call or transient focus loss also cancels automatic resume.
        if (channel == "api://event" && json.contains("player.sleepTimerExpired") &&
            runCatching { JSONObject(json).optString("type") }.getOrNull() == "player.sleepTimerExpired") {
            handler.post { onUserPause() }
        }
    }

    private fun invokeCore(
        method: String,
        paramsJson: String = "{}",
        onSuccess: (() -> Unit)? = null,
    ): ListenableFuture<*> {
        val future = SettableFuture.create<Any?>()
        runCatching {
            sendCoreRequest(
                method,
                paramsJson,
                { json ->
                    handler.post {
                        runCatching {
                            val envelope = JSONObject(json)
                            if (!envelope.optBoolean("ok")) {
                                throw playbackException(envelope.optJSONObject("error"))
                            }
                            envelope.optJSONObject("result")?.let(::applySnapshotObject)
                            onSuccess?.invoke()
                        }.onSuccess {
                            future.set(null)
                        }.onFailure { error ->
                            val failure = error.asPlaybackException()
                            playerError = failure
                            setPlaybackIntent(false)
                            future.setException(failure)
                        }
                    }
                },
            )
        }.onFailure { error ->
            val failure = error.asPlaybackException()
            playerError = failure
            setPlaybackIntent(false)
            future.setException(failure)
        }
        return future
    }

    private fun applyCoreEnvelope(json: String) {
        runCatching {
            val envelope = JSONObject(json)
            if (envelope.optBoolean("ok")) envelope.optJSONObject("result") else null
        }.getOrNull()?.let(::applySnapshotObject)
    }

    private fun applySnapshot(json: String) {
        ParsedPlayerSnapshot.parse(json)?.let(::applyParsedSnapshot)
    }

    private fun applySnapshotObject(state: JSONObject) {
        applyParsedSnapshot(ParsedPlayerSnapshot.fromJson(state))
    }

    private fun applyParsedSnapshot(parsed: ParsedPlayerSnapshot) {
        val state = parsed.json
        val queueSignature = parsed.queueSignature
        val nextPosition = state.optLong("positionMs", positionMs).coerceAtLeast(0L)
        val nextDuration = state.nullableLong("playbackDurationMs")
        val nextIndex = state.nullableInt("currentIndex") ?: C.INDEX_UNSET
        val nextShuffle = state.optBoolean("shuffle", shuffle)
        val nextRepeat = repeatModeFrom(state.optString("repeat", "off"))
        val nextPhase = CorePlaybackPhase.fromWire(state.optString("playbackState", "idle"))
        val corePlayWhenReady = if (state.has("playWhenReady")) state.optBoolean("playWhenReady") else null
        val failure = state.optJSONObject("playbackError")
        val rawVolume = state.optDouble("volume", volume.toDouble()).toFloat().coerceIn(0f, 1f)
        val nextVolume = if (state.optBoolean("isMuted", false)) 0f else rawVolume

        handler.post {
            if (closed) return@post
            // Resolve intent and queue cache on the player thread, after all earlier snapshots and commands.
            val prevProjection = projection
            val prevPhase = corePhase
            val prevIndex = currentIndex
            val prevDuration = durationMs
            val prevShuffle = shuffle
            val prevRepeat = repeatMode
            val prevVolume = volume
            val prevError = playerError
            val nowElapsed = SystemClock.elapsedRealtime()
            val expectedPosition = if (prevProjection.phase == MediaPlaybackPhase.READY &&
                prevProjection.playWhenReady &&
                positionAnchorElapsedMs > 0L
            ) {
                positionAnchorMs + (nowElapsed - positionAnchorElapsedMs).coerceAtLeast(0L)
            } else {
                positionMs
            }

            val queueChanged = queueSignature != cachedQueueSignature ||
                nextIndex != cachedActiveIndex ||
                nextDuration != cachedActiveDuration
            if (queueChanged) {
                playlist = mediaItems(state.optJSONArray("queue"), state.optJSONArray("queueEntries"), nextIndex, nextDuration)
                cachedQueueSignature = queueSignature
                cachedActiveIndex = nextIndex
                cachedActiveDuration = nextDuration
            }

            val nextProjection = projectPlaybackState(nextPhase, prevProjection.playWhenReady, corePlayWhenReady)
            val nextDurationMs = nextDuration?.takeIf { it >= 0 } ?: C.TIME_UNSET
            val nextError = if (nextProjection.error) playbackException(failure) else null
            val errorChanged = prevError?.errorCode != nextError?.errorCode || prevError?.message != nextError?.message

            positionMs = nextPosition
            durationMs = nextDurationMs
            currentIndex = nextIndex
            shuffle = nextShuffle
            repeatMode = nextRepeat
            volume = nextVolume
            corePhase = nextPhase
            projection = nextProjection
            playerError = nextError
            notifyResourceState(nextProjection.holdsPlaybackResources)

            if (shouldInvalidateCorePlayerState(
                    hasPublishedState = hasPublishedState,
                    playlistChanged = queueChanged,
                    indexChanged = prevIndex != nextIndex,
                    durationChanged = prevDuration != nextDurationMs,
                    shuffleChanged = prevShuffle != nextShuffle,
                    repeatChanged = prevRepeat != nextRepeat,
                    volumeChanged = prevVolume != nextVolume,
                    phaseChanged = prevPhase != nextPhase,
                    projectionChanged = prevProjection != nextProjection,
                    errorChanged = errorChanged,
                    nextPositionMs = nextPosition,
                    expectedPositionMs = expectedPosition,
                )
            ) {
                positionAnchorMs = nextPosition
                positionAnchorElapsedMs = nowElapsed
                hasPublishedState = true
                invalidateState()
            }
        }
    }

    private fun setPlaybackIntent(enabled: Boolean) {
        projection = projection.copy(
            playWhenReady = enabled,
            holdsPlaybackResources = when (corePhase) {
                CorePlaybackPhase.LOADING,
                CorePlaybackPhase.BUFFERING,
                CorePlaybackPhase.PLAYING,
                -> enabled
                else -> false
            },
        )
        notifyResourceState(projection.holdsPlaybackResources)
        hasPublishedState = true
        invalidateState()
    }

    private fun notifyResourceState(held: Boolean) {
        if (resourcesHeld == held) return
        resourcesHeld = held
        onPlaybackResourcesChanged(held)
    }

    private fun repeatName(mode: Int) = when (mode) {
        Player.REPEAT_MODE_ALL -> "all"
        Player.REPEAT_MODE_ONE -> "one"
        else -> "off"
    }

    private fun repeatModeFrom(mode: String) = when (mode) {
        "all" -> Player.REPEAT_MODE_ALL
        "one" -> Player.REPEAT_MODE_ONE
        else -> Player.REPEAT_MODE_OFF
    }

    private fun mediaItems(queue: JSONArray?, entries: JSONArray?, activeIndex: Int, activeDuration: Long?): List<MediaItemData> {
        if (queue == null) return emptyList()
        return buildList {
            for (index in 0 until queue.length()) {
                val song = queue.optJSONObject(index) ?: continue
                val id = song.optString("id", "queue-$index")
                val title = song.optString("title", id)
                val artists = song.optJSONArray("artists")
                val artist = buildString {
                    if (artists != null) for (artistIndex in 0 until artists.length()) {
                        val name = artists.optJSONObject(artistIndex)?.optString("name", "").orEmpty()
                        if (name.isBlank()) continue
                        if (isNotEmpty()) append(", ")
                        append(name)
                    }
                }
                val album = song.optJSONObject("album")
                    ?.optString("title")
                    ?.takeIf(String::isNotBlank)
                val artworkUri = song.optJSONObject("artwork")
                    ?.optString("src")
                    ?.takeIf(::isSafeArtworkUrl)
                    ?.let(Uri::parse)
                val metadata = MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist.takeIf(String::isNotEmpty))
                    .setAlbumTitle(album)
                    .setArtworkUri(artworkUri)
                    .build()
                val item = MediaItem.Builder()
                    .setMediaId(id)
                    .setMediaMetadata(metadata)
                    .build()
                val itemDuration = (if (index == activeIndex) activeDuration else null)
                    ?: song.nullableLong("durationMs")
                val durationUs = itemDuration?.takeIf { it in 0..Long.MAX_VALUE / 1_000 }
                    ?.times(1_000) ?: C.TIME_UNSET
                // Media3 timeline UIDs identify queue entries, including repeated copies of a song.
                val uid = entries?.optJSONObject(index)?.optString("id")?.takeIf(String::isNotBlank) ?: "legacy:$index:$id"
                add(
                    MediaItemData.Builder(uid)
                        .setMediaItem(item)
                        .setMediaMetadata(metadata)
                        .setIsSeekable(durationUs > 0)
                        .setDurationUs(durationUs)
                        .build(),
                )
            }
        }
    }

    private fun playbackException(error: JSONObject?): PlaybackException {
        val code = error?.optString("code")?.takeIf(String::isNotBlank).orEmpty()
        val message = error?.optString("message")?.takeIf(String::isNotBlank)
            ?: "YAQMC Core playback failed"
        return PlaybackException(message, null, media3ErrorCode(code))
    }

    private fun Throwable.asPlaybackException(): PlaybackException =
        this as? PlaybackException
            ?: PlaybackException(message ?: "YAQMC Core playback failed", this, PlaybackException.ERROR_CODE_REMOTE_ERROR)

    private fun JSONObject.nullableLong(name: String): Long? =
        if (!has(name) || isNull(name)) null else optLong(name)

    private fun JSONObject.nullableInt(name: String): Int? =
        if (!has(name) || isNull(name)) null else optInt(name)

    private fun MediaPlaybackPhase.toMedia3State(): Int = when (this) {
        MediaPlaybackPhase.IDLE -> Player.STATE_IDLE
        MediaPlaybackPhase.BUFFERING -> Player.STATE_BUFFERING
        MediaPlaybackPhase.READY -> Player.STATE_READY
        MediaPlaybackPhase.ENDED -> Player.STATE_ENDED
    }

    private fun failedFuture(message: String): ListenableFuture<*> =
        SettableFuture.create<Any?>().also {
            it.setException(PlaybackException(message, null, PlaybackException.ERROR_CODE_PERMISSION_DENIED))
        }

    companion object {
        private val MEDIA_AUDIO_ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        private fun isSafeArtworkUrl(value: String): Boolean = runCatching {
            val url = URI(value)
            url.scheme == "https" &&
                !url.host.isNullOrBlank() &&
                url.userInfo == null &&
                url.port == -1
        }.getOrDefault(false)

        private fun media3ErrorCode(code: String): Int = when {
            "timeout" in code -> PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            "network" in code || "streaming" in code ->
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
            "auth" in code || "login" in code -> PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED
            "premium" in code || "entitlement" in code ->
                PlaybackException.ERROR_CODE_PREMIUM_ACCOUNT_REQUIRED
            "output" in code -> PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
            "decoder" in code || "format" in code ->
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            else -> PlaybackException.ERROR_CODE_REMOTE_ERROR
        }
    }
}
