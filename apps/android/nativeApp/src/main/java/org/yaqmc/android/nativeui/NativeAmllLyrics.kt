package org.yaqmc.android.nativeui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.yaqmc.amll.model.LyricLine as AmllLine
import dev.yaqmc.amll.model.LyricWord as AmllWord
import dev.yaqmc.amll.state.AMLLPlayerState
import dev.yaqmc.amll.ui.AMLLPlayer
import dev.yaqmc.amll.ui.AMLLStyle

/**
 * Converts the provider lyric document into AMLL lines on the same timeline as [Lyrics.time]:
 * display time = media position + user adjustment - document offset. Line/word timestamps therefore
 * stay in document time while the playback clock is shifted before being pushed to the renderer.
 */
internal fun Lyrics.amllLines(settings: NativeLyricPreferences): List<AmllLine> {
    val result = ArrayList<AmllLine>(lines.size)
    for (index in lines.indices) {
        val line = lines[index]
        val start = line.start ?: continue
        if (line.text.isBlank()) continue
        val rawEnd = end(index)
        val cappedEnd = if (rawEnd == Long.MAX_VALUE) start + MAX_AMLL_LINE_MS
        else rawEnd.coerceAtMost(start + MAX_AMLL_LINE_MS)
        val lineStart = start.coerceAtLeast(0L)
        val lineEnd = cappedEnd.coerceAtLeast(lineStart)
        result += AmllLine(
            words = line.amllWords(lineStart, lineEnd, wordSynchronized),
            translatedLyric = line.translation.takeIf { showLyricSecondary(settings.translation, it, line.text, false) }.orEmpty(),
            romanLyric = line.romanization.takeIf { showLyricSecondary(settings.romanization, it, line.text, true) }.orEmpty(),
            startTimeMs = lineStart,
            endTimeMs = lineEnd,
        )
    }
    return result
}

private const val MAX_AMLL_LINE_MS = 60_000L

private fun LyricLine.amllWords(start: Long, end: Long, wordSynchronized: Boolean): List<AmllWord> {
    // AMLL renders the line by joining word texts, so punctuation/spacing that the provider left
    // between timed words must ride on the preceding word instead of being dropped.
    val spans = if (wordSynchronized && words.isNotEmpty()) wordSpans() else emptyList()
    if (spans.isEmpty()) return listOf(AmllWord(start, end, text))
    return spans.mapIndexed { index, span ->
        val wordStart = span.word.start.coerceAtLeast(0L)
        val sliceStart = if (index == 0) 0 else span.start
        val sliceEnd = spans.getOrNull(index + 1)?.start ?: text.length
        AmllWord(wordStart, span.word.end.coerceAtLeast(wordStart), text.substring(sliceStart, sliceEnd))
    }
}

private val AmllEdgeFadeBrush = Brush.verticalGradient(
    0f to Color.Transparent,
    0.06f to Color.Black,
    0.94f to Color.Black,
    1f to Color.Transparent,
)

@Composable
internal fun AmllLyricList(
    lyrics: Lyrics,
    playerFlow: StateFlow<PlayerState>,
    playing: Boolean,
    settings: NativeLyricPreferences,
    seek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    baseSize: Float? = null,
    fadeEdges: Boolean = false,
    active: Boolean = true,
) {
    val lines = remember(lyrics, settings.translation, settings.romanization, lyrics.wordSynchronized) { lyrics.amllLines(settings) }
    val state = remember(lyrics.songId) { AMLLPlayerState(initialPositionMs = 0L, initialIsPlaying = playing) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lines) { state.setLyricLines(lines) }
    LaunchedEffect(playerFlow, playing, active, settings.timingOffsetMs, lyrics.offset, lifecycle) {
        fun display(position: Long): Long =
            (position + settings.timingOffsetMs - lyrics.offset).coerceAtLeast(0L)
        val initial = playerFlow.value
        val initialPos = if (initial.duration > 0L) initial.position.coerceAtMost(initial.duration) else initial.position
        state.update(display(initialPos), active && playing)
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!playing) {
                playerFlow.map { it.position }.distinctUntilChanged().collect {
                    state.update(display(it), false)
                }
                return@repeatOnLifecycle
            }
            // Single vsync loop drives AMLL directly from Core samples, avoiding a second frame loop.
            val startedNanos = System.nanoTime()
            val startedWall = System.currentTimeMillis()
            val clock = LyricClock().apply { reset(playerFlow.value.position, startedNanos) }
            var lastSampledAt = Long.MIN_VALUE
            var lastSamplePosition = Long.MIN_VALUE
            while (isActive) {
                withFrameNanos { frameNanos ->
                    val current = playerFlow.value
                    if (current.sampledAt != lastSampledAt || current.position != lastSamplePosition) {
                        lastSampledAt = current.sampledAt
                        lastSamplePosition = current.position
                        val frameWall = startedWall + (frameNanos - startedNanos) / 1_000_000L
                        val sampleAgeMs = if (current.sampledAt > 0L) {
                            (frameWall - current.sampledAt).coerceIn(0L, 2_000L)
                        } else {
                            0L
                        }
                        clock.sync(current.position, sampleAgeMs, frameNanos)
                    }
                    val projected = clock.valueAt(frameNanos)
                    val duration = current.duration
                    val clamped = if (duration > 0L) projected.coerceAtMost(duration) else projected
                    state.update(display(clamped), true)
                }
            }
        }
    }
    // AMLL draws lines on a Canvas, so mirror the renderer's active line into semantics for
    // accessibility and UI checks without invalidating on every position tick.
    val activeText by remember(state) { derivedStateOf { state.lyricLines.getOrNull(state.activeLineIndex)?.text.orEmpty() } }
    BoxWithConstraints(modifier.fillMaxHeight().testTag("lyrics-viewport")) {
        val size = (baseSize ?: (maxHeight.value * 0.085f).coerceIn(22f, 48f)) * settings.fontScale
        val activeColor = MaterialTheme.colorScheme.primary
        val onBackground = MaterialTheme.colorScheme.onBackground
        val style = remember(activeColor, onBackground, size, settings) {
            val secondary = onBackground.copy(alpha = 0.72f)
            AMLLStyle(
                activeColor = activeColor,
                inactiveColor = onBackground.copy(alpha = 0.85f),
                secondaryActiveColor = secondary,
                secondaryInactiveColor = secondary,
                lineFontSize = size.sp,
                secondaryFontSize = (size * 0.55f).sp,
                lyricFontWeight = FontWeight(settings.fontWeight),
                enableScale = settings.scale,
                enableBlur = settings.blur,
                enableSpring = settings.spring,
                hidePassedLines = settings.hidePassed,
                wordFadeWidthEm = (settings.fadeWidth * 2f).coerceIn(0.2f, 2f),
                lineHeight = (size * settings.lineHeight).sp,
            )
        }
        val edgeFade = if (fadeEdges) Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(AmllEdgeFadeBrush, blendMode = BlendMode.DstIn)
            } else Modifier
        Box(Modifier.fillMaxSize().then(edgeFade).testTag("lyrics-surface").semantics {
            if (activeText.isNotEmpty()) contentDescription = activeText
        }) {
            AMLLPlayer(
                state = state,
                modifier = Modifier.fillMaxSize(),
                style = style,
                onLineClick = { line ->
                    val media = line.startTimeMs - settings.timingOffsetMs + lyrics.offset
                    seek(media.coerceAtLeast(0L))
                    state.seekTo(line.startTimeMs.coerceAtLeast(0L))
                },
            )
        }
    }
}

@Composable
internal fun AmllLyricList(
    lyrics: Lyrics, clock: State<Long>, playing: Boolean, settings: NativeLyricPreferences,
    seek: (Long) -> Unit, modifier: Modifier = Modifier, baseSize: Float? = null, fadeEdges: Boolean = false,
) {
    val lines = remember(lyrics, settings.translation, settings.romanization, lyrics.wordSynchronized) { lyrics.amllLines(settings) }
    val state = remember(lyrics.songId) { AMLLPlayerState(initialPositionMs = 0L, initialIsPlaying = playing) }
    LaunchedEffect(lines) { state.setLyricLines(lines) }
    LaunchedEffect(clock, playing, settings.timingOffsetMs, lyrics.offset) {
        fun display(position: Long): Long =
            (position + settings.timingOffsetMs - lyrics.offset).coerceAtLeast(0L)
        if (!playing) {
            snapshotFlow { clock.value }.collect { state.update(display(it), false) }
            return@LaunchedEffect
        }
        while (isActive) {
            withFrameNanos {
                state.update(display(clock.value), true)
            }
        }
    }
    val activeText by remember(state) { derivedStateOf { state.lyricLines.getOrNull(state.activeLineIndex)?.text.orEmpty() } }
    BoxWithConstraints(modifier.fillMaxHeight().testTag("lyrics-viewport")) {
        val size = (baseSize ?: (maxHeight.value * 0.085f).coerceIn(22f, 48f)) * settings.fontScale
        val activeColor = MaterialTheme.colorScheme.primary
        val onBackground = MaterialTheme.colorScheme.onBackground
        val style = remember(activeColor, onBackground, size, settings) {
            val secondary = onBackground.copy(alpha = 0.72f)
            AMLLStyle(
                activeColor = activeColor,
                inactiveColor = onBackground.copy(alpha = 0.85f),
                secondaryActiveColor = secondary,
                secondaryInactiveColor = secondary,
                lineFontSize = size.sp,
                secondaryFontSize = (size * 0.55f).sp,
                lyricFontWeight = FontWeight(settings.fontWeight),
                enableScale = settings.scale,
                enableBlur = settings.blur,
                enableSpring = settings.spring,
                hidePassedLines = settings.hidePassed,
                wordFadeWidthEm = (settings.fadeWidth * 2f).coerceIn(0.2f, 2f),
                lineHeight = (size * settings.lineHeight).sp,
            )
        }
        val edgeFade = if (fadeEdges) Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(AmllEdgeFadeBrush, blendMode = BlendMode.DstIn)
            } else Modifier
        Box(Modifier.fillMaxSize().then(edgeFade).testTag("lyrics-surface").semantics {
            if (activeText.isNotEmpty()) contentDescription = activeText
        }) {
            AMLLPlayer(
                state = state,
                modifier = Modifier.fillMaxSize(),
                style = style,
                onLineClick = { line ->
                    val media = line.startTimeMs - settings.timingOffsetMs + lyrics.offset
                    seek(media.coerceAtLeast(0L))
                    state.seekTo(line.startTimeMs.coerceAtLeast(0L))
                },
            )
        }
    }
}
