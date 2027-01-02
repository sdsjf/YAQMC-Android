@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.yaqmc.android.nativeui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject
import org.yaqmc.android.R

internal enum class PlayReportSummaryKind {
    Error, Disabled, Waiting, Reported, ReportedAt, Unconfirmed, UnconfirmedWithCode,
}

internal data class NativePlayReportState(
    val supported: Boolean = false, val loaded: Boolean = false, val enabled: Boolean = false,
    val reportStatus: String = "", val lastError: String = "", val lastReportedAtMs: Long? = null,
    val loading: Boolean = false, val busy: Boolean = false, val error: Boolean = false,
) {
    companion object {
        fun parse(value: JSONObject): NativePlayReportState {
            val timestamp = if (value.isNull("lastReportedAtMs")) null
            else value.optLong("lastReportedAtMs", 0L).takeIf { it > 0L }
            return NativePlayReportState(
                supported = true, loaded = true, enabled = value.optBoolean("enabled"),
                reportStatus = value.text("reportStatus"), lastError = value.text("lastErrorCode"),
                lastReportedAtMs = timestamp,
            )
        }
    }
}

internal fun formatReportTime(
    timestampMs: Long,
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String = SimpleDateFormat("HH:mm:ss", locale).apply { this.timeZone = timeZone }.format(Date(timestampMs))

internal fun resolvePlayReportSummary(state: NativePlayReportState): PlayReportSummaryKind = when {
    state.error -> PlayReportSummaryKind.Error
    !state.enabled -> PlayReportSummaryKind.Disabled
    state.reportStatus == "reported" && state.lastReportedAtMs != null -> PlayReportSummaryKind.ReportedAt
    state.reportStatus == "reported" -> PlayReportSummaryKind.Reported
    state.reportStatus == "unconfirmed" && state.lastError.isNotBlank() -> PlayReportSummaryKind.UnconfirmedWithCode
    state.reportStatus == "unconfirmed" -> PlayReportSummaryKind.Unconfirmed
    else -> PlayReportSummaryKind.Waiting
}

@Composable
private fun playReportSummaryText(
    state: NativePlayReportState,
    summaryRes: Int,
    waitingRes: Int,
    reportedRes: Int,
    reportedAtRes: Int,
    unconfirmedRes: Int,
    unconfirmedCodeRes: Int,
    errorRes: Int,
): String = when (resolvePlayReportSummary(state)) {
    PlayReportSummaryKind.Error -> stringResource(errorRes)
    PlayReportSummaryKind.Disabled -> stringResource(summaryRes)
    PlayReportSummaryKind.Waiting -> stringResource(waitingRes)
    PlayReportSummaryKind.Reported -> stringResource(reportedRes)
    PlayReportSummaryKind.ReportedAt -> stringResource(reportedAtRes, formatReportTime(state.lastReportedAtMs!!))
    PlayReportSummaryKind.Unconfirmed -> stringResource(unconfirmedRes)
    PlayReportSummaryKind.UnconfirmedWithCode -> stringResource(unconfirmedCodeRes, state.lastError)
}

@Composable
internal fun Settings(model: NativeViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account by model.account.collectAsStateWithLifecycle()
    LaunchedEffect(model, lifecycle, account.providerId, account.profileId, account.revision) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            model.loadSettingsQuality()
            model.loadPlayReport(quiet = true)
            model.loadRecentPlayReport(quiet = true)
            while (isActive) {
                delay(3_000)
                model.refreshActivePlayReports()
            }
        }
    }
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val quality by model.quality.collectAsStateWithLifecycle()
    val qualityBusy by model.qualityBusy.collectAsStateWithLifecycle()
    val playReport by model.playReport.collectAsStateWithLifecycle()
    val recentPlayReport by model.recentPlayReport.collectAsStateWithLifecycle()
    val playReportSummary = playReportSummaryText(
        state = playReport,
        summaryRes = R.string.native_play_report_summary,
        waitingRes = R.string.native_play_report_waiting,
        reportedRes = R.string.native_play_report_reported,
        reportedAtRes = R.string.native_play_report_reported_at,
        unconfirmedRes = R.string.native_play_report_unconfirmed,
        unconfirmedCodeRes = R.string.native_play_report_unconfirmed_code,
        errorRes = R.string.native_play_report_error,
    )
    val recentPlayReportSummary = playReportSummaryText(
        state = recentPlayReport,
        summaryRes = R.string.native_recent_play_report_summary,
        waitingRes = R.string.native_recent_play_report_waiting,
        reportedRes = R.string.native_recent_play_report_reported,
        reportedAtRes = R.string.native_recent_play_report_reported_at,
        unconfirmedRes = R.string.native_recent_play_report_unconfirmed,
        unconfirmedCodeRes = R.string.native_recent_play_report_unconfirmed_code,
        errorRes = R.string.native_recent_play_report_error,
    )
    var languageDialog by rememberSaveable { mutableStateOf(false) }
    var qualityDialog by rememberSaveable { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().testTag("settings-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            NativeSettingsGroup(stringResource(R.string.native_settings_playback)) {
                NativeSettingRow(stringResource(R.string.native_default_quality), stringResource(NativePlayback.qualityLabel(quality)), "settings-quality", !qualityBusy) { qualityDialog = true }
                NativeSettingsDivider()
                NativeSwitchRow(stringResource(R.string.native_allow_concurrent_playback), stringResource(R.string.native_allow_concurrent_playback_summary),
                    preferences.allowConcurrentPlayback, model::setAllowConcurrentPlayback, tag = "settings-concurrent-playback")
                if (playReport.supported) {
                    NativeSettingsDivider()
                    NativeSwitchRow(stringResource(R.string.native_play_report), playReportSummary, playReport.enabled, model::setPlayReport,
                        tag = "settings-play-report", enabled = !playReport.busy && !playReport.loading)
                }
                if (recentPlayReport.supported) {
                    NativeSettingsDivider()
                    NativeSwitchRow(stringResource(R.string.native_recent_play_report), recentPlayReportSummary, recentPlayReport.enabled, model::setRecentPlayReport,
                        tag = "settings-recent-play-report", enabled = !recentPlayReport.busy && !recentPlayReport.loading)
                }
                NativeSettingsDivider()
                NativeSwitchRow(stringResource(R.string.native_lyricon_output), stringResource(R.string.native_lyricon_output_summary),
                    preferences.lyriconEnabled, model::setLyriconEnabled, tag = "settings-lyricon-output")
                NativeSettingsDivider()
                NativeSwitchRow(stringResource(R.string.native_session_lyrics), stringResource(R.string.native_session_lyrics_summary),
                    preferences.sessionLyricsEnabled, model::setSessionLyricsEnabled, tag = "settings-session-lyrics")
                NativeSettingsDivider()
                NativeSettingRow(stringResource(R.string.native_lyric_settings), tag = "settings-lyrics") { model.navigate(NativeRoute("lyric-settings")) }
            }
        }
        item {
            NativeSettingsGroup(stringResource(R.string.native_settings_personalization)) {
                NativeSettingRow(stringResource(R.string.native_appearance), nativeThemeLabel(preferences.theme), "settings-appearance") { model.navigate(NativeRoute("appearance-settings")) }
                NativeSettingsDivider()
                NativeSettingRow(stringResource(R.string.native_language), stringResource(when (preferences.language) {
                    "zh-CN" -> R.string.native_chinese; "en-US" -> R.string.native_english; else -> R.string.native_system
                }), "settings-language") { languageDialog = true }
            }
        }
        item {
            NativeSettingsGroup(stringResource(R.string.native_settings_maintenance)) {
                NativeSettingRow(stringResource(R.string.native_cache_breakdown), tag = "settings-storage") { model.navigate(NativeRoute("storage-settings")) }
                NativeSettingsDivider()
                NativeSettingRow(stringResource(R.string.native_diag_title), tag = "settings-diagnostics") { model.navigate(NativeRoute("diagnostics")) }
                NativeSettingsDivider()
                NativeSettingRow(stringResource(R.string.native_about_title), tag = "settings-about") { model.navigate(NativeRoute("about")) }
            }
        }
    }
    if (languageDialog) NativeChoiceDialog(stringResource(R.string.native_language), preferences.language,
        listOf("system" to stringResource(R.string.native_system), "zh-CN" to stringResource(R.string.native_chinese), "en-US" to stringResource(R.string.native_english)),
        "language", { languageDialog = false }, model::setLanguage)
    if (qualityDialog) NativeAlertDialog(onDismissRequest = { qualityDialog = false }, title = { Text(stringResource(R.string.native_default_quality)) },
        text = { Column { QualityChoices(quality, null) { qualityDialog = false; model.changeQuality(it) } } },
        confirmButton = { NativeTextButton(onClick = { qualityDialog = false }) { Text(stringResource(R.string.native_cancel)) } })
}

/** M3 Expressive tonal container shared by settings groups and info cards. */
@Composable
internal fun NativeTonalSurface(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.largeIncreased,
        color = MaterialTheme.colorScheme.surfaceContainerLow, contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(content = content)
    }
}

/** Page-level section heading used across browsing and statistics screens. */
@Composable
internal fun NativeSectionTitle(title: String, modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleLarge) {
    Text(title, modifier, style = style, fontWeight = FontWeight.SemiBold)
}

/** M3 Expressive settings section: a quiet label above a tonal container grouping related rows. */
@Composable
internal fun NativeSettingsGroup(title: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        if (title != null) Text(title, Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        NativeTonalSurface(content = content)
    }
}

@Composable
internal fun NativeSettingsDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp),
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

/** Padded section for sliders, choice groups and other controls without ListItem insets. */
@Composable
internal fun NativeSettingsBlock(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
internal fun NativeSettingRow(title: String, summary: String = "", tag: String = "", enabled: Boolean = true, click: () -> Unit) {
    ListItem(
        supportingContent = if (summary.isBlank()) null else ({ Text(summary) }),
        trailingContent = { Icon(NativeIcons.ChevronRight, null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().testTag(tag).clickable(enabled = enabled, onClick = click),
    ) { Text(title) }
}

@Composable
internal fun NativeSwitchRow(title: String, summary: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit,
    tag: String = "", enabled: Boolean = true) {
    ListItem(
        supportingContent = if (summary.isBlank()) null else ({ Text(summary) }),
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().testTag(tag)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
    ) { Text(title) }
}

@Composable
internal fun NativeTextRow(text: String) {
    ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent)) { Text(text) }
}

@Composable
internal fun nativeThemeLabel(theme: String): String = stringResource(when (theme) {
    "light" -> R.string.native_light; "dark" -> R.string.native_dark; else -> R.string.native_system
})

@Composable
internal fun NativeChoiceDialog(title: String, current: String, choices: List<Pair<String, String>>, tag: String, close: () -> Unit, select: (String) -> Unit) {
    NativeAlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        Column(Modifier.selectableGroup()) {
            choices.forEach { (value, label) ->
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(current == value, role = Role.RadioButton, onClick = { select(value); close() })
                    .testTag("$tag-$value"), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = current == value, onClick = null)
                    Text(label, Modifier.padding(start = 12.dp))
                }
            }
        }
    }, confirmButton = { NativeTextButton(onClick = close) { Text(stringResource(R.string.native_cancel)) } })
}

@Composable
internal fun StorageSettings(model: NativeViewModel) {
    val cache by model.cache.collectAsStateWithLifecycle()
    val busy by model.cacheBusy.collectAsStateWithLifecycle()
    val error by model.cacheError.collectAsStateWithLifecycle()
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.cacheStats() }
    LazyColumn(Modifier.fillMaxSize().testTag("storage-settings"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (busy) item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
        if (error) item { Text(stringResource(R.string.native_load_failed), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 4.dp)) }
        if (cache == null && !error && !busy) item { Text(stringResource(R.string.native_cache_loading),
            modifier = Modifier.padding(horizontal = 4.dp)) }
        cache?.let { details ->
            item {
                NativeSettingsGroup {
                    NativeSettingsBlock {
                        Text(stringResource(R.string.native_cache_total, readableBytes(details.totalBytes)), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.native_cache_limits,
                            readableCacheLimit(details.mediaLimitBytes, stringResource(R.string.native_cache_unlimited)),
                            readableBytes(details.artworkLimitBytes)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    NativeSettingsDivider()
                    NativeTextRow(stringResource(R.string.native_cache_media, details.mediaEntries, readableBytes(details.mediaBytes)))
                    NativeSettingsDivider()
                    NativeTextRow(stringResource(R.string.native_cache_artwork, details.artworkEntries, readableBytes(details.artworkBytes)))
                    NativeSettingsDivider()
                    NativeTextRow(stringResource(R.string.native_cache_metadata, details.metadataEntries))
                    NativeSettingsDivider()
                    NativeTextRow(stringResource(R.string.native_cache_lyrics, details.lyricEntries))
                }
            }
            item {
                val unlimitedLabel = stringResource(R.string.native_cache_unlimited)
                NativeSettingsGroup(stringResource(R.string.native_cache_media_limit_title)) {
                    NativeSettingsBlock {
                        Text(stringResource(R.string.native_cache_media_limit_hint),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MEDIA_CACHE_LIMIT_OPTIONS.forEach { option ->
                                NativeToggleButton(
                                    checked = details.mediaLimitBytes == option,
                                    onCheckedChange = { if (details.mediaLimitBytes != option) model.setMediaCacheLimit(option) },
                                    enabled = !busy,
                                    modifier = Modifier.testTag("cache-limit-$option"),
                                ) { Text(readableCacheLimit(option, unlimitedLabel)) }
                            }
                        }
                    }
                }
            }
        }
        item { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NativeOutlinedButton(onClick = { model.cacheStats() }, enabled = !busy) { Text(stringResource(R.string.native_refresh)) }
            NativeTextButton(onClick = { confirmClear = true }, enabled = !busy) { Text(stringResource(R.string.native_clear_cache)) }
        } }
    }
    if (confirmClear) Confirm(stringResource(R.string.native_confirm_clear_cache), { confirmClear = false }) { model.cacheStats(clear = true) }
}
