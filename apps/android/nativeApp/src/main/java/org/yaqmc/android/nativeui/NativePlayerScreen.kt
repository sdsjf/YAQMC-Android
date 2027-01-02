@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import android.app.Activity
import android.os.Build
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.yaqmc.android.R

internal data class DisplayModeSpec(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRate: Float,
)

internal fun selectHighRefreshModeId(
    current: DisplayModeSpec?,
    supported: List<DisplayModeSpec>,
): Int? {
    if (supported.isEmpty()) return null
    val candidates = if (current != null) {
        supported.filter {
            it.physicalWidth == current.physicalWidth &&
                it.physicalHeight == current.physicalHeight
        }
    } else {
        val resolutions = supported.map { it.physicalWidth to it.physicalHeight }.distinct()
        if (resolutions.size == 1) supported else emptyList()
    }
    if (candidates.isEmpty()) return null
    val preferred = candidates
        .filter { it.refreshRate in 115f..130f }
        .maxByOrNull { it.refreshRate }
        ?: candidates.maxByOrNull { it.refreshRate }
    return preferred?.modeId
}

internal fun shouldRequestHighRefresh(
    lyricsVisible: Boolean,
    playing: Boolean,
    phase: String,
): Boolean = lyricsVisible && playing && phase == "playing"

/**
 * Some panels render apps at a fraction of the selected display mode (on ColorOS the 90 Hz mode
 * renders 45 fps, while the 120 Hz mode renders 60 fps). The adaptive refresh policy then holds
 * the lyric scroll animation at 45 fps no matter how smooth its curve is, so ask for the 120 Hz
 * tier while the lyric view is actively playing and restore the previous mode otherwise.
 */
@Composable
private fun PlayerHighRefresh(enabled: Boolean) {
    if (!enabled) return
    val view = LocalView.current
    DisposableEffect(view) {
        val activity = view.context as? Activity
        val window = activity?.window
        val previous = window?.attributes?.preferredDisplayModeId ?: 0
        val display = view.display ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity?.display
        } else {
            @Suppress("DEPRECATION")
            window?.windowManager?.defaultDisplay
        }
        val currentSpec = display?.mode?.let {
            DisplayModeSpec(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate)
        }
        val supportedSpecs = display?.supportedModes.orEmpty().map {
            DisplayModeSpec(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate)
        }
        val modeId = selectHighRefreshModeId(currentSpec, supportedSpecs)
        if (window != null && modeId != null && modeId != previous) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = modeId }
        }
        onDispose {
            if (window != null && window.attributes.preferredDisplayModeId != previous) {
                window.attributes = window.attributes.apply { preferredDisplayModeId = previous }
            }
        }
    }
}

/** The listening surface has its own chrome; playback and lyric state remain owned by the model. */
@Composable
internal fun NowPlaying(
    model: NativeViewModel, share: (Track) -> Unit, pager: PagerState,
    presetLayout: Boolean, selectPresetLayout: (Boolean) -> Unit,
    sharedArtwork: (@Composable (Track) -> Modifier)? = null,
    movingCover: coil3.Image? = null,
) {
    val player by model.collectPlayerSlice { it.withoutTick() }
    val lyrics by model.lyrics.collectAsStateWithLifecycle()
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val lyricsVisible = presetLayout || pager.currentPage == 1 || pager.targetPage == 1
    PlayerHighRefresh(enabled = shouldRequestHighRefresh(lyricsVisible, player.playing, player.phase))
    val track = player.current
    val scope = rememberCoroutineScope()
    val selectPage: (Int) -> Unit = { index ->
        selectPresetLayout(false)
        scope.launch { pager.animateScrollToPage(index) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val playerLandscape = maxWidth >= 600.dp && maxWidth > maxHeight
        val chromeMaxWidth = if (playerLandscape) NativePlayerLandscapeContentMaxWidth else NativePlayerPortraitContentMaxWidth
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Row(Modifier.widthIn(max = chromeMaxWidth).fillMaxWidth().height(56.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (!model.back()) model.navigate(NativeRoute(), true) }, modifier = Modifier.testTag("player-collapse")) {
                        Icon(NativeIcons.ChevronDown, stringResource(R.string.native_player_collapse), Modifier.size(30.dp))
                    }
                    PlayerTabs(pager, presetLayout, selectPage, Modifier.weight(1f))
                    if (track != null) DevicePlaybackControl(track, model)
                    if (track != null) TrackMenu(track, model, share, playbackOptions = true, presetLayout = { selectPresetLayout(true) })
                    else Spacer(Modifier.size(48.dp))
                }
            }
            if (track == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.native_select_song)) }
            } else if (presetLayout) {
                PresetNowPlaying(model, share)
            } else HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth().testTag("player-pages")) { page ->
                val artworkModifier = if (pager.settledPage == page) sharedArtwork?.invoke(track) ?: Modifier else Modifier
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val availableHeight = maxHeight
                    val landscape = maxWidth >= 600.dp && maxWidth > maxHeight
                    if (page == 1) {
                        val header: @Composable (Modifier) -> Unit = { modifier ->
                            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                                Artwork(playerCoverImage(track.artwork), artworkModifier.size(48.dp).clickable { selectPage(0) }, movingCover = movingCover)
                                Box(Modifier.weight(1f).padding(start = 14.dp)) { PlayerMetadata(track, model, compact = true) }
                                PlayerFavorite(track, model)
                            }
                        }
                        val lyricPane: @Composable (Modifier) -> Unit = { modifier ->
                            Box(modifier.clipToBounds()) {
                                LyricList(
                                    lyrics = lyrics,
                                    playerFlow = model.player,
                                    settings = preferences.lyrics,
                                    seek = { model.command("player_seek", JSONObject().put("positionMs", it)) },
                                    modifier = Modifier.fillMaxSize(),
                                    baseSize = 30f,
                                    fadeEdges = true,
                                    playing = player.playing && player.phase == "playing",
                                    active = lyricsVisible,
                                )
                            }
                        }
                        if (landscape) {
                            Row(Modifier.widthIn(max = NativePlayerLandscapeContentMaxWidth).fillMaxSize().align(Alignment.Center).padding(24.dp),
                                horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                Column(Modifier.weight(0.48f).fillMaxHeight()) {
                                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                                        header(Modifier.fillMaxWidth())
                                    }
                                    PlayerControls(player, model, compact = true)
                                }
                                lyricPane(Modifier.weight(0.52f).fillMaxHeight())
                            }
                        } else {
                            Column(Modifier.widthIn(max = NativePlayerPortraitContentMaxWidth).fillMaxSize().align(Alignment.Center).padding(top = 12.dp)) {
                                header(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
                                lyricPane(Modifier.weight(1f).fillMaxWidth().padding(top = 12.dp))
                                PlayerControls(player, model, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp))
                            }
                        }
                    } else if (landscape) {
                        Row(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                            PlayerCover(track, Modifier.weight(1f).fillMaxHeight(), artworkModifier, movingCover) { selectPage(1) }
                            Column(Modifier.weight(1f).fillMaxHeight()) {
                                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Bottom) {
                                    PlayerSongInfo(track, player, model)
                                }
                                PlayerControls(player, model, compact = true)
                            }
                        }
                    } else {
                        val horizontalPadding = if (maxWidth < 360.dp) 20.dp else 28.dp
                        Column(Modifier.widthIn(max = 480.dp).fillMaxSize().align(Alignment.Center).padding(horizontal = horizontalPadding).padding(bottom = 20.dp)) {
                            PlayerCover(track, Modifier.weight(1f).fillMaxWidth(), artworkModifier, movingCover) { selectPage(1) }
                            // Metadata can scroll at large font sizes; playback controls keep their position.
                            Column(Modifier.heightIn(max = availableHeight * 0.38f).verticalScroll(rememberScrollState()).testTag("player-main-controls")) {
                                PlayerSongInfo(track, player, model)
                                PlayerLyricTeaser(lyrics, model, preferences.lyrics) { selectPage(1) }
                            }
                            Spacer(Modifier.height(16.dp))
                            PlayerControls(player, model)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerTabs(pager: PagerState, presetLayout: Boolean, selectPage: (Int) -> Unit, modifier: Modifier) {
    Layout(modifier = modifier.selectableGroup(), content = {
        listOf("cover" to R.string.native_player_cover, "lyrics" to R.string.native_player_lyrics).forEachIndexed { index, (value, label) ->
            val selected = if (presetLayout) index == 1 else pager.targetPage == index
            Column(Modifier.selectable(selected, role = Role.Tab, onClick = { selectPage(index) })
                .testTag("player-tab-$value").padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.height(46.dp).widthIn(min = 16.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(label), style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = if (selected) 1f else 0.55f))
                }
                Spacer(Modifier.height(2.dp))
            }
        }
        Box(Modifier.size(16.dp, 2.dp).background(MaterialTheme.colorScheme.primary, CircleShape).testTag("player-tab-indicator"))
    }) { measurables, constraints ->
        val tabConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val cover = measurables[0].measure(tabConstraints)
        val lyrics = measurables[1].measure(tabConstraints.offset(horizontal = -cover.width))
        val indicator = measurables[2].measure(tabConstraints)
        val tabWidth = cover.width + lyrics.width
        val width = constraints.constrainWidth(tabWidth)
        val height = constraints.constrainHeight(maxOf(cover.height, lyrics.height))
        val start = ((width - tabWidth) / 2f).roundToInt()

        layout(width, height) {
            cover.placeRelative(start, 0)
            lyrics.placeRelative(start + cover.width, 0)
            // Read the pager offset during placement so dragging doesn't recompose the tabs.
            val page = if (presetLayout) 1f else (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, 1f)
            val center = start + cover.width / 2f + page * tabWidth / 2f
            indicator.placeRelative((center - indicator.width / 2f).roundToInt(), height - indicator.height)
        }
    }
}

@Composable
internal fun PlayerBackdrop(settings: NativeAppearancePreferences, artwork: String?, modifier: Modifier = Modifier) {
    Box(modifier) {
        NativeBackdrop(if (settings.background == "default") settings.copy(background = "artwork", influence = 65) else settings,
            artwork, Modifier.matchParentSize())
        if (settings.background == "default") Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
            MaterialTheme.colorScheme.background.copy(alpha = 0.05f), MaterialTheme.colorScheme.background.copy(alpha = 0.9f)))))
    }
}

@Composable
private fun PlayerCover(track: Track, modifier: Modifier, artworkModifier: Modifier, movingCover: coil3.Image?, showLyrics: () -> Unit) {
    val label = stringResource(R.string.native_player_show_lyrics)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, (maxHeight - 40.dp).coerceAtLeast(0.dp), 380.dp)
        val coverShape = MaterialTheme.shapes.largeIncreased
        Artwork(playerCoverImage(track.artwork), artworkModifier.size(side).shadow(18.dp, coverShape)
            .clip(coverShape).clickable(onClickLabel = label, onClick = showLyrics)
            .semantics { contentDescription = label }.testTag("player-cover"), movingCover = movingCover)
    }
}

@Composable
private fun PlayerMetadata(track: Track, model: NativeViewModel, compact: Boolean = false) {
    val available = track.providerId == "qqmusic"
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp)) {
        Text(track.title.ifBlank { stringResource(R.string.native_unknown_song) },
            Modifier.clickable(enabled = available) { model.openTrack(track) },
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold, maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            track.artistLinks.forEach { artist ->
                Text(artist.title, Modifier.clickable(enabled = available && artist.id.isNotBlank()) {
                    model.navigate(NativeRoute("artist", artist.id, providerId = track.providerId, profileId = track.profileId))
                }.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PlayerSongInfo(track: Track, player: PlayerState, model: NativeViewModel) {
    val available = track.providerId == "qqmusic"
    val qualityBusy by model.qualityBusy.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PlayerMetadata(track, model) }
            PlayerFavorite(track, model)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            QualityPicker(player.selection.requested, player.selection, enabled = available && !qualityBusy, compact = true) { model.changeQuality(it, current = true) }
            track.albumLink?.let { album ->
                Text(album.title, Modifier.weight(1f).clickable(enabled = available && album.id.isNotBlank()) {
                    model.navigate(NativeRoute("album", album.id, providerId = track.providerId, profileId = track.profileId))
                }.padding(start = 8.dp, top = 8.dp, bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PlayerFavorite(track: Track, model: NativeViewModel) {
    val account by model.account.collectAsStateWithLifecycle()
    val favorites by model.favorites.collectAsStateWithLifecycle()
    val pending by model.pendingFavorites.collectAsStateWithLifecycle()
    val favorite = favorites[track.key] ?: track.favorite
    NativeIconButton(enabled = track.key !in pending && (!account.authenticated || account.canFavorite(track)),
        onClick = { model.favorite(track) }, size = NativeIconButtonSize.Small,
        modifier = Modifier.testTag("player-favorite")) {
        if (track.key in pending) CircularWavyProgressIndicator(Modifier.size(20.dp), stroke = with(LocalDensity.current) { Stroke(width = 2.dp.toPx()) })
        else Icon(if (favorite) NativeIcons.HeartFilled else NativeIcons.Heart,
            stringResource(if (favorite) R.string.native_unfavorite else R.string.native_favorite),
            Modifier.size(NativeIconButtonSize.Small.iconSize()),
            tint = if (favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.8f))
    }
}

@Composable
private fun PlayerLyricTeaser(lyrics: Lyrics, model: NativeViewModel, settings: NativeLyricPreferences, showLyrics: () -> Unit) {
    val position by model.collectPlayerSlice { it.position }
    val line = remember(lyrics, position, settings.timingOffsetMs) {
        lyrics.lines.getOrNull(lyrics.activeIndex(position, settings.timingOffsetMs))?.text
            ?: lyrics.lines.firstOrNull()?.text
    }
    NativeTextButton(onClick = showLyrics, contentPadding = PaddingValues(vertical = 8.dp), modifier = Modifier.fillMaxWidth().testTag("player-lyric-teaser")) {
        Text(line ?: stringResource(R.string.native_player_show_lyrics), Modifier.fillMaxWidth(), maxLines = 1,
            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerProgressSection(model: NativeViewModel, entryId: String?, trackKey: String?, duration: Long) {
    val position by model.collectPlayerSlice { it.position }
    var seeking by remember(entryId, trackKey) { mutableStateOf<Float?>(null) }
    val progressLabel = stringResource(R.string.native_progress)
    val sliderState = rememberSliderState(
        seeking ?: position.coerceIn(0, duration).toFloat(),
        0,
        0f..duration.coerceAtLeast(1).toFloat(),
    )
    LaunchedEffect(seeking, position, duration) {
        if (seeking == null) sliderState.value = position.coerceIn(0, duration).toFloat()
    }
    Slider(
        state = sliderState,
        onValueChange = { seeking = it; sliderState.value = it },
        enabled = duration > 0,
        onValueChangeFinished = {
            seeking?.let { model.command("player_seek", JSONObject().put("positionMs", it.toLong())) }
            seeking = null
        },
        modifier = Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = progressLabel }.testTag("player-progress"),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatTime(seeking?.toLong() ?: position), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f))
        Text(formatTime(duration), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlayerControls(player: PlayerState, model: NativeViewModel, modifier: Modifier = Modifier, compact: Boolean = false) {
    val qualityBusy by model.qualityBusy.collectAsStateWithLifecycle()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PlayerProgressSection(model, player.currentEntry?.id, player.current?.key, player.duration)
        Row(Modifier.fillMaxWidth().padding(top = if (compact) 4.dp else 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            PlaybackModeControl(player, model)
            val transport = NativeIconButtonSize.Medium
            val playSize = if (compact) NativeIconButtonSize.Medium else NativeIconButtonSize.Large
            NativeIconButton(onClick = { model.command("player_previous") }, size = transport) {
                Icon(NativeIcons.SkipBack, stringResource(R.string.native_previous),
                    Modifier.size(transport.iconSize()))
            }
            NativeFilledIconButton(onClick = { model.command("player_toggle") }, size = playSize,
                modifier = Modifier.testTag("player-toggle")) {
                Icon(if (player.playing) NativeIcons.Pause else NativeIcons.Play,
                    stringResource(if (player.playing) R.string.native_pause else R.string.native_play),
                    Modifier.size(playSize.iconSize()))
            }
            NativeIconButton(onClick = { model.command("player_next") }, size = transport) {
                Icon(NativeIcons.SkipForward, stringResource(R.string.native_next),
                    Modifier.size(transport.iconSize()))
            }
            NativeIconButton(onClick = { model.openQueue() }, size = NativeIconButtonSize.Small) {
                Icon(NativeIcons.ListMusic, stringResource(R.string.native_queue),
                    Modifier.size(NativeIconButtonSize.Small.iconSize()),
                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f))
            }
        }
        if (qualityBusy || player.busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        PlaybackStatus(player)
        if (player.phase.endsWith("error") && player.retryable) NativeTextButton(onClick = { model.command("player_play") }) { Text(stringResource(R.string.native_retry)) }
    }
}
