@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.yaqmc.android.nativeui

import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.yaqmc.android.R

/**
 * Desktop parity for the MV page: Core resolves the provider stream through its loopback
 * proxy, and Media3 renders the returned video URL with simple local controls.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun MvPage(model: NativeViewModel) {
    val state by model.page.collectAsStateWithLifecycle()
    val video = state.page.raw
    val streamUrl = video.text("streamUrl")
    val title = video.text("title")
    val artist = video.text("artist")
    val description = video.text("description")
    val duration = video.optLong("durationMs")
    val playCount = video.optLong("playCount")
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,
            )
        }
    }
    var playing by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0L) }
    var mediaDuration by remember { mutableStateOf(0L) }
    var failure by remember { mutableStateOf<PlaybackException?>(null) }

    DisposableEffect(lifecycle, player) {
        val syncProgress = {
            position = player.currentPosition.coerceAtLeast(0)
            mediaDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: duration
        }
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                syncProgress()
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    syncProgress()
                }
            }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                syncProgress()
            }
            override fun onPlayerError(error: PlaybackException) { failure = error }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.clearVideoSurface()
            player.release()
        }
    }
    LaunchedEffect(streamUrl) {
        failure = null
        if (streamUrl.isNotBlank()) {
            player.setMediaItem(MediaItem.fromUri(streamUrl))
            player.prepare()
        }
    }
    LaunchedEffect(playing, streamUrl, lifecycle) {
        position = player.currentPosition.coerceAtLeast(0)
        mediaDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: duration
        if (!playing) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                position = player.currentPosition.coerceAtLeast(0)
                mediaDuration = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: duration
                delay(250)
            }
        }
    }

    if (state.loading && !state.loaded) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(48.dp)) }
        return
    }
    state.error?.let { error ->
        Box(Modifier.fillMaxSize().padding(20.dp)) { ErrorRetry(error) { model.load(refresh = true) } }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("mv-page")) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
            if (streamUrl.isNotBlank()) {
                AndroidView(factory = { view ->
                    SurfaceView(view).also { player.setVideoSurfaceView(it) }
                }, update = { it.keepScreenOn = playing }, modifier = Modifier.fillMaxSize())
            }
            if (buffering) CircularWavyProgressIndicator(Modifier.size(44.dp), color = Color.White)
            if (!playing && streamUrl.isNotBlank()) IconButton(onClick = {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }, modifier = Modifier.size(72.dp).testTag("mv-toggle")) {
                Icon(NativeIcons.Play, stringResource(R.string.native_play), Modifier.size(48.dp), tint = Color.White)
            }
        }
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            var seeking by remember { mutableStateOf<Float?>(null) }
            val sliderState = rememberSliderState(seeking ?: position.coerceIn(0, mediaDuration.coerceAtLeast(0)).toFloat(), 0,
                0f..mediaDuration.coerceAtLeast(1).toFloat())
            LaunchedEffect(seeking, position, mediaDuration) {
                if (seeking == null) sliderState.value = position.coerceIn(0, mediaDuration.coerceAtLeast(0)).toFloat()
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = {
                    if (player.isPlaying) player.pause() else {
                        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                        player.play()
                    }
                }, enabled = streamUrl.isNotBlank()) {
                    Icon(if (playing) NativeIcons.Pause else NativeIcons.Play,
                        stringResource(if (playing) R.string.native_pause else R.string.native_play))
                }
                Slider(state = sliderState, onValueChange = { seeking = it; sliderState.value = it },
                    onValueChangeFinished = { seeking?.let { player.seekTo(it.toLong()) }; seeking = null },
                    enabled = mediaDuration > 0, modifier = Modifier.weight(1f).testTag("mv-progress"))
                Text(formatTime(seeking?.toLong() ?: position), style = MaterialTheme.typography.labelSmall)
                Text(formatTime(mediaDuration), style = MaterialTheme.typography.labelSmall)
            }
            Text(title.ifBlank { stringResource(R.string.native_mv) }, style = MaterialTheme.typography.headlineSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (artist.isNotBlank()) Text(artist, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val views = if (playCount > 0) stringResource(R.string.native_mv_views, compactCount(playCount, locale)) else ""
            Text(listOf(formatTime(duration), views).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            failure?.let { Text(stringResource(R.string.native_playback_unavailable), color = MaterialTheme.colorScheme.error) }
            if (description.isNotBlank()) Text(description, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

internal fun compactCount(value: Long, locale: Locale = Locale.getDefault()): String {
    val chinese = locale.language == "zh"
    return when {
        chinese && value >= 100_000_000 -> String.format(Locale.ROOT, "%.1f亿", value / 100_000_000.0)
        chinese && value >= 10_000 -> String.format(Locale.ROOT, "%.1f万", value / 10_000.0)
        !chinese && value >= 1_000_000_000 -> String.format(Locale.ROOT, "%.1fB", value / 1_000_000_000.0)
        !chinese && value >= 1_000_000 -> String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0)
        !chinese && value >= 1_000 -> String.format(Locale.ROOT, "%.1fK", value / 1_000.0)
        else -> value.toString()
    }
}
