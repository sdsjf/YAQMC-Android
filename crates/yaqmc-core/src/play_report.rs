//! Opt-in listening duration reports (`imusic_tj`) and official recently-played
//! sync (`ReportPlayRecentlyInfo`) driven by real local playback.
//!
//! Both switches are persisted independently per QQ Music profile and default
//! to off. Event observation captures start/pause/buffering/seek/completion
//! transitions accurately, while a periodic ticker handles sampling heartbeats
//! and prolonged pause flushes. Failures never affect local playback and are
//! never retried automatically.
use crate::{
    bootstrap::CoreServices,
    player::{
        ApiEvent, ObserverFollowupEvent, PlayReportSample, PlaybackState, PlayerEventObserver,
    },
    storage::StorageService,
    CoreHandle,
};
use serde::Serialize;
use serde_json::Value;
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio::sync::{watch, Notify};
use yaqmc_provider_api::{
    MusicProvider, PlayDurationReport, ProviderCommandError, ProviderProfileKey, ProviderResult,
    RecentPlayReport,
};

const SAMPLE_INTERVAL: Duration = Duration::from_secs(3);
const REPORT_TIMEOUT: Duration = Duration::from_secs(25);
const SHUTDOWN_FLUSH_TIMEOUT: Duration = Duration::from_secs(3);
const PAUSE_FLUSH_DELAY: Duration = Duration::from_secs(10);
/// Ignore shorter fragments (for example an accidental click-and-skip).
const MIN_REPORT_MS: u64 = 1_000;
/// Minimum actual playback before syncing a track to official Recently Played.
const RECENT_PLAY_THRESHOLD_MS: u64 = 5_000;
/// A position jump larger than this is treated as a seek artifact, not listening.
const MAX_SAMPLE_DELTA_MS: u64 = 10_000;
/// Fallback cap for a single Audio Offload deep-sleep delta when track duration is unknown.
const MAX_OFFLOAD_DELTA_CAP_MS: u64 = 3_600_000;
/// Maximum tail credited on natural completion after the last position sample.
const MAX_COMPLETION_TAIL_MS: u64 = 2_000;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum ReportKind {
    Duration,
    RecentPlay,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PlayReportStatus {
    enabled: bool,
    platform: &'static str,
    report_status: &'static str,
    last_error_code: Option<String>,
    last_reported_at_ms: Option<u64>,
}

#[derive(Clone, Debug, PartialEq)]
struct PendingPlay {
    scope: ProviderProfileKey,
    generation: u64,
    duration_revision: Option<u64>,
    recent_revision: Option<u64>,
    recent_reported: bool,
    completed: bool,
    track_id: String,
    song_id: u64,
    audio_duration_ms: u64,
    co_singer: String,
    session_id: u64,
    queue_entry_id: Option<String>,
    seek_revision: u64,
    last_position_ms: u64,
    /// Unflushed playback duration for `imusic_tj`.
    played_ms: u64,
    /// Total actual local playback accumulated for this `(session_id, queue_entry_id)`.
    total_played_ms: u64,
    last_state: PlaybackState,
    last_sample_wall_ms: u64,
    paused_since: Option<Instant>,
    paused_since_wall_ms: Option<u64>,
}

struct ActivePlay {
    scope: ProviderProfileKey,
    generation: u64,
    track_id: String,
    song_id: u64,
    audio_duration_ms: u64,
    co_singer: String,
    session_id: u64,
    queue_entry_id: Option<String>,
    seek_revision: u64,
    position_ms: u64,
    playback_state: PlaybackState,
}

struct DurationFlushJob {
    scope: ProviderProfileKey,
    generation: u64,
    revision: u64,
    played_ms: u64,
    report: PlayDurationReport,
}

struct RecentFlushJob {
    scope: ProviderProfileKey,
    generation: u64,
    revision: u64,
    total_played_ms: u64,
    report: RecentPlayReport,
}

#[derive(Default)]
struct FlushBatch {
    duration: Option<DurationFlushJob>,
    recent: Option<RecentFlushJob>,
}

impl FlushBatch {
    fn is_empty(&self) -> bool {
        self.duration.is_none() && self.recent.is_none()
    }
}

impl PendingPlay {
    fn start(
        active: &ActivePlay,
        duration_revision: Option<u64>,
        recent_revision: Option<u64>,
        now: Instant,
        now_wall_ms: u64,
    ) -> Self {
        let paused = active.playback_state == PlaybackState::Paused;
        Self {
            scope: active.scope.clone(),
            generation: active.generation,
            duration_revision,
            recent_revision,
            recent_reported: false,
            completed: false,
            track_id: active.track_id.clone(),
            song_id: active.song_id,
            audio_duration_ms: active.audio_duration_ms,
            co_singer: active.co_singer.clone(),
            session_id: active.session_id,
            queue_entry_id: active.queue_entry_id.clone(),
            seek_revision: active.seek_revision,
            last_position_ms: active.position_ms,
            played_ms: 0,
            total_played_ms: 0,
            last_state: active.playback_state,
            last_sample_wall_ms: now_wall_ms,
            paused_since: paused.then_some(now),
            paused_since_wall_ms: paused.then_some(now_wall_ms),
        }
    }

    fn matches(&self, active: &ActivePlay) -> bool {
        self.scope == active.scope
            && self.generation == active.generation
            && self.track_id == active.track_id
            && self.session_id == active.session_id
            && self.queue_entry_id == active.queue_entry_id
    }

    fn refresh_metadata(&mut self, active: &ActivePlay) {
        if self.song_id == 0 && active.song_id > 0 {
            self.song_id = active.song_id;
        }
        if self.audio_duration_ms == 0 && active.audio_duration_ms > 0 {
            self.audio_duration_ms = active.audio_duration_ms;
        }
        if self.co_singer.is_empty() && !active.co_singer.is_empty() {
            self.co_singer = active.co_singer.clone();
        }
    }

    fn sample_fields(
        &mut self,
        position_ms: u64,
        seek_revision: u64,
        playback_state: PlaybackState,
        now: Instant,
        now_wall_ms: u64,
    ) {
        let credit_delta = playback_state == PlaybackState::Playing
            || (playback_state == PlaybackState::Paused
                && self.last_state == PlaybackState::Playing);
        if credit_delta
            && seek_revision == self.seek_revision
            && position_ms >= self.last_position_ms
        {
            let raw_delta = position_ms - self.last_position_ms;
            let wall_elapsed = now_wall_ms.saturating_sub(self.last_sample_wall_ms);
            let max_track_cap = if self.audio_duration_ms > 0 {
                self.audio_duration_ms.max(MAX_SAMPLE_DELTA_MS)
            } else {
                MAX_OFFLOAD_DELTA_CAP_MS
            };
            let delta_cap = if wall_elapsed > MAX_SAMPLE_DELTA_MS {
                wall_elapsed.saturating_add(2_000).min(max_track_cap)
            } else {
                MAX_SAMPLE_DELTA_MS
            };
            let delta = raw_delta.min(delta_cap);
            self.played_ms = self.played_ms.saturating_add(delta);
            self.total_played_ms = self.total_played_ms.saturating_add(delta);
        }
        match playback_state {
            PlaybackState::Playing | PlaybackState::Buffering => {
                // Keep the pending track intact without advancing the pause-flush
                // timer while actively playing or buffering mid-song.
                self.paused_since = None;
                self.paused_since_wall_ms = None;
            }
            PlaybackState::Paused => {
                if self.paused_since.is_none() {
                    self.paused_since = Some(now);
                }
                if self.paused_since_wall_ms.is_none() {
                    self.paused_since_wall_ms = Some(now_wall_ms);
                }
            }
            _ => {}
        }
        self.last_position_ms = position_ms;
        self.seek_revision = seek_revision;
        self.last_state = playback_state;
        self.last_sample_wall_ms = now_wall_ms;
    }

    fn sample(&mut self, active: &ActivePlay, now: Instant, now_wall_ms: u64) {
        self.refresh_metadata(active);
        self.sample_fields(
            active.position_ms,
            active.seek_revision,
            active.playback_state,
            now,
            now_wall_ms,
        );
    }

    fn mark_completed(&mut self) {
        self.completed = true;
        if self.paused_since.is_none() && self.audio_duration_ms > self.last_position_ms {
            let tail = (self.audio_duration_ms - self.last_position_ms).min(MAX_COMPLETION_TAIL_MS);
            self.played_ms = self.played_ms.saturating_add(tail);
            self.total_played_ms = self.total_played_ms.saturating_add(tail);
            self.last_position_ms = self.last_position_ms.saturating_add(tail);
        }
    }

    fn recent_eligible(&self) -> bool {
        self.total_played_ms >= RECENT_PLAY_THRESHOLD_MS
            || (self.completed && self.total_played_ms >= MIN_REPORT_MS)
    }

    fn duration_report(&self) -> Option<PlayDurationReport> {
        let played_seconds = self.played_ms.saturating_add(500) / 1_000;
        if played_seconds == 0 {
            return None;
        }
        Some(PlayDurationReport {
            track_id: self.track_id.clone(),
            song_id: self.song_id,
            played_seconds,
            audio_duration_ms: self.audio_duration_ms,
            co_singer: self.co_singer.clone(),
            account_generation: self.generation,
        })
    }

    fn recent_report(&self, played_at_sec: u64) -> RecentPlayReport {
        RecentPlayReport {
            track_id: self.track_id.clone(),
            song_id: self.song_id,
            played_at_sec,
            account_generation: self.generation,
        }
    }
}

struct ReportState {
    status: PlayReportStatus,
    generation: u64,
    revision: u64,
}

#[derive(Default)]
struct Inner {
    states: HashMap<String, ReportState>,
    pending: Option<PendingPlay>,
}

impl Inner {
    fn active_revision(&self, scope: &ProviderProfileKey, kind: ReportKind) -> Option<u64> {
        self.states
            .get(&setting(scope, kind))
            .filter(|state| state.status.enabled)
            .map(|state| state.revision)
    }

    fn matches_enabled(
        &self,
        scope: &ProviderProfileKey,
        kind: ReportKind,
        generation: u64,
        revision: u64,
    ) -> bool {
        self.states.get(&setting(scope, kind)).is_some_and(|state| {
            state.status.enabled && state.generation == generation && state.revision == revision
        })
    }

    fn build_flush_for_final(&self, pending: &PendingPlay, played_at_sec: u64) -> FlushBatch {
        let mut batch = FlushBatch::default();
        if let Some(revision) = pending.duration_revision {
            if pending.played_ms >= MIN_REPORT_MS
                && self.matches_enabled(
                    &pending.scope,
                    ReportKind::Duration,
                    pending.generation,
                    revision,
                )
            {
                if let Some(report) = pending.duration_report() {
                    batch.duration = Some(DurationFlushJob {
                        scope: pending.scope.clone(),
                        generation: pending.generation,
                        revision,
                        played_ms: pending.played_ms,
                        report,
                    });
                }
            }
        }
        if !pending.recent_reported {
            if let Some(revision) = pending.recent_revision {
                if pending.recent_eligible()
                    && self.matches_enabled(
                        &pending.scope,
                        ReportKind::RecentPlay,
                        pending.generation,
                        revision,
                    )
                {
                    batch.recent = Some(RecentFlushJob {
                        scope: pending.scope.clone(),
                        generation: pending.generation,
                        revision,
                        total_played_ms: pending.total_played_ms,
                        report: pending.recent_report(played_at_sec),
                    });
                }
            }
        }
        batch
    }

    fn build_non_destructive_flush(
        &self,
        pending: &mut PendingPlay,
        now: Instant,
        now_wall_ms: u64,
        played_at_sec: u64,
    ) -> FlushBatch {
        let mut batch = FlushBatch::default();
        if let Some(revision) = pending.duration_revision {
            if pending.played_ms >= MIN_REPORT_MS
                && self.matches_enabled(
                    &pending.scope,
                    ReportKind::Duration,
                    pending.generation,
                    revision,
                )
            {
                if let Some(report) = pending.duration_report() {
                    let played_ms = pending.played_ms;
                    pending.played_ms = 0;
                    if pending.paused_since.is_some() {
                        pending.paused_since = Some(now);
                    }
                    if pending.paused_since_wall_ms.is_some() {
                        pending.paused_since_wall_ms = Some(now_wall_ms);
                    }
                    batch.duration = Some(DurationFlushJob {
                        scope: pending.scope.clone(),
                        generation: pending.generation,
                        revision,
                        played_ms,
                        report,
                    });
                }
            }
        }
        if !pending.recent_reported {
            if let Some(revision) = pending.recent_revision {
                if pending.recent_eligible()
                    && self.matches_enabled(
                        &pending.scope,
                        ReportKind::RecentPlay,
                        pending.generation,
                        revision,
                    )
                {
                    pending.recent_reported = true;
                    batch.recent = Some(RecentFlushJob {
                        scope: pending.scope.clone(),
                        generation: pending.generation,
                        revision,
                        total_played_ms: pending.total_played_ms,
                        report: pending.recent_report(played_at_sec),
                    });
                }
            }
        }
        batch
    }
}

#[derive(Default)]
pub(crate) struct PlayReportService {
    inner: Mutex<Inner>,
    gate: Arc<tokio::sync::Mutex<()>>,
    wake: Notify,
}

fn setting(scope: &ProviderProfileKey, kind: ReportKind) -> String {
    match kind {
        ReportKind::Duration => format!("qqmusic:play-report:{}", scope.profile_id),
        ReportKind::RecentPlay => format!("qqmusic:recent-play-report:{}", scope.profile_id),
    }
}

fn unix_timestamp_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

fn unix_timestamp_sec() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn parse_playback_state(value: &str) -> Option<PlaybackState> {
    match value {
        "idle" => Some(PlaybackState::Idle),
        "loading" => Some(PlaybackState::Loading),
        "buffering" => Some(PlaybackState::Buffering),
        "playing" => Some(PlaybackState::Playing),
        "paused" => Some(PlaybackState::Paused),
        "stopped" => Some(PlaybackState::Stopped),
        "ended" => Some(PlaybackState::Ended),
        "recoverable-error" => Some(PlaybackState::RecoverableError),
        "fatal-error" => Some(PlaybackState::FatalError),
        _ => None,
    }
}

fn failure(code: &str) -> ProviderCommandError {
    ProviderCommandError {
        code: code.into(),
        message: "listening duration reporting is unavailable".into(),
        retryable: false,
    }
}

fn provider(
    core: &CoreHandle,
    scope: &ProviderProfileKey,
) -> ProviderResult<Arc<dyn MusicProvider>> {
    core.providers()
        .require_provider_profile(Some(&scope.provider_id), Some(&scope.profile_id))?
        .legacy_provider()
        .ok_or_else(|| failure("unsupported-operation"))
}

impl PlayReportService {
    pub(crate) fn configure(
        &self,
        core: &CoreHandle,
        scope: ProviderProfileKey,
        enabled: Option<bool>,
    ) -> ProviderResult<PlayReportStatus> {
        self.configure_kind(core, scope, ReportKind::Duration, enabled)
    }

    pub(crate) fn configure_recent(
        &self,
        core: &CoreHandle,
        scope: ProviderProfileKey,
        enabled: Option<bool>,
    ) -> ProviderResult<PlayReportStatus> {
        self.configure_kind(core, scope, ReportKind::RecentPlay, enabled)
    }

    fn configure_kind(
        &self,
        core: &CoreHandle,
        scope: ProviderProfileKey,
        kind: ReportKind,
        enabled: Option<bool>,
    ) -> ProviderResult<PlayReportStatus> {
        if scope.provider_id != "qqmusic" {
            return Err(failure("unsupported-operation"));
        }
        let generation = provider(core, &scope)?.account_generation();
        self.configure_storage(&core.storage(), scope, generation, kind, enabled)
    }

    fn configure_storage(
        &self,
        storage: &StorageService,
        scope: ProviderProfileKey,
        generation: u64,
        kind: ReportKind,
        enabled: Option<bool>,
    ) -> ProviderResult<PlayReportStatus> {
        let key = setting(&scope, kind);
        if let Some(enabled) = enabled {
            storage
                .set_setting(&key, if enabled { "true" } else { "false" })
                .map_err(|_| failure("storage-failure"))?;
        }
        let persisted = storage
            .get_setting(&key)
            .map_err(|_| failure("storage-failure"))?
            .as_deref()
            == Some("true");
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        let (status, revision, changed) = {
            let state = inner.states.entry(key).or_insert_with(|| ReportState {
                status: PlayReportStatus {
                    enabled: persisted,
                    platform: if cfg!(target_os = "android") {
                        "android"
                    } else {
                        "desktop"
                    },
                    report_status: "not-sent",
                    last_error_code: None,
                    last_reported_at_ms: None,
                },
                generation,
                revision: 0,
            });
            let changed = state.status.enabled != persisted || state.generation != generation;
            if changed {
                state.generation = generation;
                state.revision = state.revision.wrapping_add(1);
                state.status.enabled = persisted;
                state.status.report_status = "not-sent";
                state.status.last_error_code = None;
                state.status.last_reported_at_ms = None;
            }
            (state.status.clone(), state.revision, changed)
        };
        if let Some(pending) = inner
            .pending
            .as_mut()
            .filter(|pending| pending.scope == scope)
        {
            if pending.generation != generation {
                inner.pending = None;
            } else if !persisted {
                match kind {
                    ReportKind::Duration => pending.duration_revision = None,
                    ReportKind::RecentPlay => pending.recent_revision = None,
                }
                if pending.duration_revision.is_none() && pending.recent_revision.is_none() {
                    inner.pending = None;
                }
            } else if changed {
                match kind {
                    ReportKind::Duration => {
                        pending.duration_revision = Some(revision);
                        pending.played_ms = 0;
                    }
                    ReportKind::RecentPlay => {
                        pending.recent_revision = Some(revision);
                        pending.recent_reported = false;
                    }
                }
            }
        }
        Ok(status)
    }

    pub(crate) fn start(
        self: Arc<Self>,
        services: Arc<CoreServices>,
        mut shutdown: watch::Receiver<bool>,
        runtime: &tokio::runtime::Handle,
    ) {
        runtime.spawn(async move {
            let mut ticks = tokio::time::interval(SAMPLE_INTERVAL);
            ticks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    biased;
                    _ = shutdown.changed() => break,
                    _ = self.wake.notified() => {
                        if *shutdown.borrow() {
                            break;
                        }
                        self.tick(&services).await;
                    }
                    _ = ticks.tick() => {
                        if *shutdown.borrow() {
                            break;
                        }
                        self.tick(&services).await;
                    }
                }
            }
        });
    }

    pub(crate) async fn flush_on_shutdown(&self, services: &CoreServices) {
        let _ = tokio::time::timeout(SHUTDOWN_FLUSH_TIMEOUT, async {
            let _guard = self.gate.lock().await;
            let sample = services.player.play_report_sample().await;
            let active = active_play(&sample, services);
            let now = Instant::now();
            let now_wall_ms = unix_timestamp_ms();
            let played_at_sec = unix_timestamp_sec();
            let batch = {
                let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                let Some(mut pending) = inner.pending.take() else {
                    return;
                };
                if let Some(active) = active.as_ref().filter(|active| pending.matches(active)) {
                    pending.sample(active, now, now_wall_ms);
                }
                inner.build_flush_for_final(&pending, played_at_sec)
            };
            if !batch.is_empty() {
                self.dispatch_batch(services, batch, SHUTDOWN_FLUSH_TIMEOUT)
                    .await;
            }
        })
        .await;
    }

    pub(crate) async fn flush_pending(
        &self,
        services: &CoreServices,
        timeout: Duration,
        only_if_paused: bool,
    ) {
        let _ = tokio::time::timeout(timeout, async {
            let _guard = self.gate.lock().await;
            let sample = services.player.play_report_sample().await;
            if only_if_paused && sample.playback_state != PlaybackState::Paused {
                return;
            }
            let active = active_play(&sample, services);
            if let Some(active) = &active {
                let Ok(duration_status) = self.configure_storage(
                    &services.storage,
                    active.scope.clone(),
                    active.generation,
                    ReportKind::Duration,
                    None,
                ) else {
                    return;
                };
                let Ok(recent_status) = self.configure_storage(
                    &services.storage,
                    active.scope.clone(),
                    active.generation,
                    ReportKind::RecentPlay,
                    None,
                ) else {
                    return;
                };
                if !duration_status.enabled && !recent_status.enabled {
                    let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                    if inner
                        .pending
                        .as_ref()
                        .is_some_and(|pending| pending.scope == active.scope)
                    {
                        inner.pending = None;
                    }
                    return;
                }
            }

            let now = Instant::now();
            let now_wall_ms = unix_timestamp_ms();
            let played_at_sec = unix_timestamp_sec();
            let batch = {
                let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                let Some(mut pending) = inner.pending.take() else {
                    return;
                };
                if let Some(active) = active.as_ref().filter(|active| pending.matches(active)) {
                    let duration_rev = inner.active_revision(&active.scope, ReportKind::Duration);
                    let recent_rev = inner.active_revision(&active.scope, ReportKind::RecentPlay);
                    pending.sample(active, now, now_wall_ms);
                    if duration_rev.is_some() {
                        pending.duration_revision = duration_rev;
                    }
                    if recent_rev.is_some() && pending.recent_revision.is_none() {
                        pending.recent_revision = recent_rev;
                    }
                    let batch = inner.build_non_destructive_flush(
                        &mut pending,
                        now,
                        now_wall_ms,
                        played_at_sec,
                    );
                    inner.pending = Some(pending);
                    batch
                } else {
                    inner.build_flush_for_final(&pending, played_at_sec)
                }
            };
            drop(_guard);

            if !batch.is_empty() {
                self.dispatch_batch(services, batch, timeout).await;
            }
        })
        .await;
    }

    async fn tick(&self, services: &CoreServices) {
        let Ok(_guard) = self.gate.try_lock() else {
            return;
        };
        let sample = services.player.play_report_sample().await;
        let active = active_play(&sample, services);

        if let Some(active) = &active {
            let Ok(duration_status) = self.configure_storage(
                &services.storage,
                active.scope.clone(),
                active.generation,
                ReportKind::Duration,
                None,
            ) else {
                return;
            };
            let Ok(recent_status) = self.configure_storage(
                &services.storage,
                active.scope.clone(),
                active.generation,
                ReportKind::RecentPlay,
                None,
            ) else {
                return;
            };
            if !duration_status.enabled && !recent_status.enabled {
                let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                if inner
                    .pending
                    .as_ref()
                    .is_some_and(|pending| pending.scope == active.scope)
                {
                    inner.pending = None;
                }
                return;
            }
        }

        let now = Instant::now();
        let now_wall_ms = unix_timestamp_ms();
        let played_at_sec = unix_timestamp_sec();
        let batch = {
            let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
            self.advance_locked(&mut inner, active.as_ref(), now, now_wall_ms, played_at_sec)
        };
        drop(_guard);

        if !batch.is_empty() {
            self.dispatch_batch(services, batch, REPORT_TIMEOUT).await;
        }
    }

    fn advance_locked(
        &self,
        inner: &mut Inner,
        active: Option<&ActivePlay>,
        now: Instant,
        now_wall_ms: u64,
        played_at_sec: u64,
    ) -> FlushBatch {
        match active {
            Some(active) => {
                let duration_rev = inner.active_revision(&active.scope, ReportKind::Duration);
                let recent_rev = inner.active_revision(&active.scope, ReportKind::RecentPlay);
                let same_pending = inner
                    .pending
                    .as_ref()
                    .is_some_and(|pending| pending.matches(active));
                if same_pending {
                    let mut batch = FlushBatch::default();
                    let pending = inner.pending.as_mut().expect("pending exists");
                    pending.sample(active, now, now_wall_ms);
                    if duration_rev.is_some() {
                        pending.duration_revision = duration_rev;
                    }
                    if recent_rev.is_some() && pending.recent_revision.is_none() {
                        pending.recent_revision = recent_rev;
                    }
                    let should_send_recent = !pending.recent_reported
                        && pending.recent_revision.is_some()
                        && pending.recent_eligible();
                    if should_send_recent {
                        let rev = pending.recent_revision.expect("recent revision");
                        pending.recent_reported = true;
                        batch.recent = Some(RecentFlushJob {
                            scope: pending.scope.clone(),
                            generation: pending.generation,
                            revision: rev,
                            total_played_ms: pending.total_played_ms,
                            report: pending.recent_report(played_at_sec),
                        });
                    }
                    let pause_delay_ms = PAUSE_FLUSH_DELAY.as_millis() as u64;
                    let pause_elapsed = pending.paused_since.is_some_and(|since| {
                        now.saturating_duration_since(since) >= PAUSE_FLUSH_DELAY
                    }) || pending.paused_since_wall_ms.is_some_and(
                        |since_wall| now_wall_ms.saturating_sub(since_wall) >= pause_delay_ms,
                    );
                    let pause_flush_due = pause_elapsed
                        && pending.duration_revision.is_some()
                        && pending.played_ms >= MIN_REPORT_MS;
                    if pause_flush_due {
                        if let Some(report) = pending.duration_report() {
                            let rev = pending.duration_revision.expect("duration revision");
                            let played_ms = pending.played_ms;
                            pending.played_ms = 0;
                            pending.paused_since = Some(now);
                            pending.paused_since_wall_ms = Some(now_wall_ms);
                            batch.duration = Some(DurationFlushJob {
                                scope: pending.scope.clone(),
                                generation: pending.generation,
                                revision: rev,
                                played_ms,
                                report,
                            });
                        }
                    }
                    batch
                } else {
                    let old = inner.pending.take();
                    if duration_rev.is_some() || recent_rev.is_some() {
                        inner.pending = Some(PendingPlay::start(
                            active,
                            duration_rev,
                            recent_rev,
                            now,
                            now_wall_ms,
                        ));
                    }
                    old.map(|old| inner.build_flush_for_final(&old, played_at_sec))
                        .unwrap_or_default()
                }
            }
            None => inner
                .pending
                .take()
                .map(|old| inner.build_flush_for_final(&old, played_at_sec))
                .unwrap_or_default(),
        }
    }

    async fn dispatch_batch(&self, services: &CoreServices, batch: FlushBatch, timeout: Duration) {
        match (batch.duration, batch.recent) {
            (Some(duration), Some(recent)) => {
                tokio::join!(
                    self.flush_duration(services, duration, timeout),
                    self.flush_recent(services, recent, timeout),
                );
            }
            (Some(duration), None) => self.flush_duration(services, duration, timeout).await,
            (None, Some(recent)) => self.flush_recent(services, recent, timeout).await,
            (None, None) => {}
        }
    }

    async fn flush_duration(
        &self,
        services: &CoreServices,
        job: DurationFlushJob,
        timeout: Duration,
    ) {
        let Ok(facade) = services
            .providers
            .require_provider_profile(Some(&job.scope.provider_id), Some(&job.scope.profile_id))
        else {
            return;
        };
        let Some(provider) = facade.legacy_provider() else {
            return;
        };
        if provider.account_generation() != job.generation {
            return;
        }
        let result = tokio::time::timeout(timeout, provider.report_play_duration(&job.report))
            .await
            .unwrap_or_else(|_| Err(failure("timeout")));
        tracing::debug!(
            target: "play_report",
            report = "duration",
            song_id = job.report.song_id,
            played_ms = job.played_ms,
            ok = result.is_ok(),
            error = result
                .as_ref()
                .err()
                .map(|error| error.code.as_str())
                .unwrap_or(""),
            "listening duration report completed"
        );
        self.record_outcome(
            &job.scope,
            ReportKind::Duration,
            job.generation,
            job.revision,
            result,
        );
    }

    async fn flush_recent(&self, services: &CoreServices, job: RecentFlushJob, timeout: Duration) {
        let Ok(facade) = services
            .providers
            .require_provider_profile(Some(&job.scope.provider_id), Some(&job.scope.profile_id))
        else {
            return;
        };
        let Some(provider) = facade.legacy_provider() else {
            return;
        };
        if provider.account_generation() != job.generation {
            return;
        }
        let result = tokio::time::timeout(timeout, provider.report_recent_play(&job.report))
            .await
            .unwrap_or_else(|_| Err(failure("timeout")));
        tracing::debug!(
            target: "play_report",
            report = "recent",
            song_id = job.report.song_id,
            total_played_ms = job.total_played_ms,
            ok = result.is_ok(),
            error = result
                .as_ref()
                .err()
                .map(|error| error.code.as_str())
                .unwrap_or(""),
            "official recent play report completed"
        );
        self.record_outcome(
            &job.scope,
            ReportKind::RecentPlay,
            job.generation,
            job.revision,
            result,
        );
    }

    fn record_outcome(
        &self,
        scope: &ProviderProfileKey,
        kind: ReportKind,
        generation: u64,
        revision: u64,
        result: ProviderResult<()>,
    ) {
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        let Some(state) = inner.states.get_mut(&setting(scope, kind)) else {
            return;
        };
        if !state.status.enabled || state.generation != generation || state.revision != revision {
            return;
        }
        match result {
            Ok(()) => {
                state.status.report_status = "reported";
                state.status.last_error_code = None;
                state.status.last_reported_at_ms = Some(unix_timestamp_ms());
            }
            Err(error) => {
                state.status.report_status = "unconfirmed";
                state.status.last_error_code = Some(error.code);
            }
        }
    }
}

impl PlayerEventObserver for PlayReportService {
    fn observe(&self, event: &ApiEvent) -> Option<ObserverFollowupEvent> {
        match event.event_type.as_str() {
            "player.transition" => {
                let from_session_id = event.data.get("fromSessionId").and_then(Value::as_u64)?;
                let completed =
                    event.data.get("reason").and_then(Value::as_str) == Some("completed");
                let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                if let Some(pending) = inner
                    .pending
                    .as_mut()
                    .filter(|pending| pending.session_id == from_session_id)
                {
                    if completed {
                        pending.mark_completed();
                    }
                    drop(inner);
                    self.wake.notify_one();
                }
            }
            "player.position" | "player.playback" | "player.seeked" | "player.track"
            | "player.error" => {
                let session_id = event.data.get("sessionId").and_then(Value::as_u64);
                let position_ms = event.data.get("positionMs").and_then(Value::as_u64);
                let seek_revision = event.data.get("lastSeekRevision").and_then(Value::as_u64);
                let state = event
                    .data
                    .get("playbackState")
                    .and_then(Value::as_str)
                    .and_then(parse_playback_state);
                let now = Instant::now();
                let now_wall_ms = unix_timestamp_ms();
                let should_wake = {
                    let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
                    match (inner.pending.as_mut(), session_id) {
                        (Some(pending), Some(sid)) if pending.session_id == sid => {
                            if let (Some(pos), Some(seek_rev), Some(st)) =
                                (position_ms, seek_revision, state)
                            {
                                pending.sample_fields(pos, seek_rev, st, now, now_wall_ms);
                            }
                            event.event_type != "player.position"
                                || matches!(
                                    state,
                                    Some(
                                        PlaybackState::Idle
                                            | PlaybackState::Stopped
                                            | PlaybackState::Ended
                                            | PlaybackState::RecoverableError
                                            | PlaybackState::FatalError
                                    )
                                )
                                || (!pending.recent_reported
                                    && pending.recent_revision.is_some()
                                    && pending.recent_eligible())
                        }
                        (Some(_), _) => true,
                        (None, _) => state == Some(PlaybackState::Playing),
                    }
                };
                if should_wake {
                    self.wake.notify_one();
                }
            }
            _ => {}
        }
        None
    }
}

fn active_play(sample: &PlayReportSample, services: &CoreServices) -> Option<ActivePlay> {
    if !matches!(
        sample.playback_state,
        PlaybackState::Playing | PlaybackState::Paused | PlaybackState::Buffering
    ) || !sample.reportable_source
    {
        return None;
    }
    let song = sample.current_song.as_ref()?;
    let reference = song
        .provider
        .as_ref()
        .filter(|reference| reference.provider_id == "qqmusic")?;
    let scope = ProviderProfileKey::new(&reference.provider_id, &reference.profile_id).ok()?;
    let facade = services
        .providers
        .require_provider_profile(Some(&scope.provider_id), Some(&scope.profile_id))
        .ok()?;
    let provider = facade.legacy_provider()?;
    let audio_duration_ms = if song.duration_ms > 0 {
        song.duration_ms
    } else {
        sample.playback_duration_ms.unwrap_or(0)
    };
    Some(ActivePlay {
        scope,
        generation: provider.account_generation(),
        track_id: reference.track_id.clone(),
        song_id: reference.numeric_id.unwrap_or(0),
        audio_duration_ms,
        co_singer: song
            .artists
            .first()
            .map(|artist| artist.name.clone())
            .unwrap_or_default(),
        session_id: sample.session_id,
        queue_entry_id: sample.current_queue_entry_id.clone(),
        seek_revision: sample.last_seek_revision,
        position_ms: sample.position_ms,
        playback_state: sample.playback_state,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn active(position_ms: u64, playback_state: PlaybackState) -> ActivePlay {
        ActivePlay {
            scope: ProviderProfileKey::new("qqmusic", "work").unwrap(),
            generation: 7,
            track_id: "track".into(),
            song_id: 97_773,
            audio_duration_ms: 269_000,
            co_singer: "周杰伦".into(),
            session_id: 1,
            queue_entry_id: Some("entry".into()),
            seek_revision: 0,
            position_ms,
            playback_state,
        }
    }

    #[test]
    fn switches_are_independent_opt_in_persisted_and_profile_scoped() {
        let storage = StorageService::temporary();
        let service = PlayReportService::default();
        let scope = ProviderProfileKey::new("qqmusic", "work").unwrap();
        assert!(
            !service
                .configure_storage(&storage, scope.clone(), 1, ReportKind::Duration, None)
                .unwrap()
                .enabled
        );
        assert!(
            !service
                .configure_storage(&storage, scope.clone(), 1, ReportKind::RecentPlay, None)
                .unwrap()
                .enabled
        );
        let mut play = active(100, PlaybackState::Playing);
        play.generation = 1;
        service.inner.lock().unwrap().pending = Some(PendingPlay::start(
            &play,
            Some(0),
            Some(0),
            Instant::now(),
            1_000,
        ));
        assert!(
            service
                .configure_storage(&storage, scope.clone(), 1, ReportKind::Duration, Some(true))
                .unwrap()
                .enabled
        );
        assert!(
            !service
                .configure_storage(&storage, scope.clone(), 1, ReportKind::RecentPlay, None)
                .unwrap()
                .enabled
        );
        assert!(
            !service
                .configure_storage(
                    &storage,
                    ProviderProfileKey::new("qqmusic", "default").unwrap(),
                    1,
                    ReportKind::Duration,
                    None
                )
                .unwrap()
                .enabled
        );
        // Re-enable RecentPlay for this scope, then disabling Duration keeps pending alive.
        assert!(
            service
                .configure_storage(
                    &storage,
                    scope.clone(),
                    1,
                    ReportKind::RecentPlay,
                    Some(true)
                )
                .unwrap()
                .enabled
        );
        // Disabling only Duration keeps pending alive for RecentPlay.
        assert!(
            !service
                .configure_storage(
                    &storage,
                    scope.clone(),
                    1,
                    ReportKind::Duration,
                    Some(false)
                )
                .unwrap()
                .enabled
        );
        let pending = service
            .inner
            .lock()
            .unwrap()
            .pending
            .clone()
            .expect("pending kept");
        assert!(pending.duration_revision.is_none());
        assert!(pending.recent_revision.is_some());
        // Disabling RecentPlay too clears pending.
        assert!(
            !service
                .configure_storage(
                    &storage,
                    scope.clone(),
                    1,
                    ReportKind::RecentPlay,
                    Some(false)
                )
                .unwrap()
                .enabled
        );
        assert!(service.inner.lock().unwrap().pending.is_none());
    }

    #[test]
    fn accumulates_position_delta_without_counting_pauses_buffering_or_seeks() {
        let now = Instant::now();
        let mut pending = PendingPlay::start(
            &active(1_000, PlaybackState::Playing),
            Some(1),
            Some(1),
            now,
            1_000,
        );
        pending.sample(&active(4_000, PlaybackState::Playing), now, 4_000);
        assert_eq!(pending.played_ms, 3_000);
        pending.sample(&active(5_500, PlaybackState::Buffering), now, 5_500);
        pending.sample(&active(7_000, PlaybackState::Buffering), now, 7_000);
        assert_eq!(pending.played_ms, 3_000);
        assert!(pending.paused_since.is_none());
        assert!(pending.paused_since_wall_ms.is_none());
        pending.sample(&active(7_000, PlaybackState::Playing), now, 7_000);
        assert_eq!(pending.played_ms, 3_000);
        pending.sample(&active(10_000, PlaybackState::Playing), now, 10_000);
        assert_eq!(pending.played_ms, 6_000);
        pending.sample(&active(10_000, PlaybackState::Paused), now, 10_000);
        pending.sample(&active(13_000, PlaybackState::Paused), now, 13_000);
        assert_eq!(pending.played_ms, 6_000);
        let mut seek = active(90_000, PlaybackState::Playing);
        seek.seek_revision = 1;
        pending.sample(&seek, now, 14_000);
        assert_eq!(pending.played_ms, 6_000);
        let mut resumed = active(92_000, PlaybackState::Playing);
        resumed.seek_revision = 1;
        pending.sample(&resumed, now, 16_000);
        assert_eq!(pending.played_ms, 8_000);
        assert_eq!(pending.total_played_ms, 8_000);
        let report = pending.duration_report().unwrap();
        assert_eq!(report.played_seconds, 8);
        assert_eq!(report.song_id, 97_773);
        assert_eq!(report.account_generation, 7);
    }

    #[test]
    fn buffering_keeps_pending_intact_and_pause_timeout_flushes_without_duplicate_recent() {
        let storage = StorageService::temporary();
        let service = PlayReportService::default();
        let scope = ProviderProfileKey::new("qqmusic", "work").unwrap();
        service
            .configure_storage(&storage, scope.clone(), 7, ReportKind::Duration, Some(true))
            .unwrap();
        service
            .configure_storage(&storage, scope, 7, ReportKind::RecentPlay, Some(true))
            .unwrap();

        let t0 = Instant::now();
        let mut inner = service.inner.lock().unwrap();
        assert!(service
            .advance_locked(
                &mut inner,
                Some(&active(0, PlaybackState::Playing)),
                t0,
                100_000,
                100
            )
            .is_empty());
        // Mid-song buffering does not split or drop pending.
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(2_500, PlaybackState::Buffering)),
            t0 + Duration::from_secs(2),
            102_000,
            102,
        );
        assert!(batch.is_empty());
        assert!(inner.pending.is_some());

        // Cross 5s threshold -> triggers RecentPlay once.
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(7_500, PlaybackState::Playing)),
            t0 + Duration::from_secs(7),
            107_000,
            107,
        );
        assert!(batch.duration.is_none());
        assert_eq!(batch.recent.unwrap().report.played_at_sec, 107);

        // Pause starts timer; before 10s nothing flushes.
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(7_500, PlaybackState::Paused)),
            t0 + Duration::from_secs(8),
            108_000,
            108,
        );
        assert!(batch.is_empty());
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(7_500, PlaybackState::Paused)),
            t0 + Duration::from_secs(17),
            117_000,
            117,
        );
        assert!(batch.is_empty());

        // After 10s pause -> flushes Duration only and zeroes played_ms.
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(7_500, PlaybackState::Paused)),
            t0 + Duration::from_secs(18),
            118_000,
            118,
        );
        assert_eq!(batch.duration.unwrap().report.played_seconds, 5);
        assert!(batch.recent.is_none());
        assert_eq!(inner.pending.as_ref().unwrap().played_ms, 0);
        assert!(inner.pending.as_ref().unwrap().recent_reported);

        // Resume and stop -> only newly played seconds flush, no duplicate recent.
        let _ = service.advance_locked(
            &mut inner,
            Some(&active(7_500, PlaybackState::Playing)),
            t0 + Duration::from_secs(20),
            120_000,
            120,
        );
        let _ = service.advance_locked(
            &mut inner,
            Some(&active(11_500, PlaybackState::Playing)),
            t0 + Duration::from_secs(24),
            124_000,
            124,
        );
        let batch =
            service.advance_locked(&mut inner, None, t0 + Duration::from_secs(25), 125_000, 125);
        assert_eq!(batch.duration.unwrap().report.played_seconds, 4);
        assert!(batch.recent.is_none());
    }

    #[test]
    fn event_observer_credits_completion_tail_for_short_track_recent_sync() {
        let storage = StorageService::temporary();
        let service = PlayReportService::default();
        let scope = ProviderProfileKey::new("qqmusic", "work").unwrap();
        service
            .configure_storage(&storage, scope.clone(), 7, ReportKind::Duration, Some(true))
            .unwrap();
        service
            .configure_storage(&storage, scope, 7, ReportKind::RecentPlay, Some(true))
            .unwrap();

        let mut short = active(0, PlaybackState::Playing);
        short.audio_duration_ms = 3_000;
        let now_wall = unix_timestamp_ms();
        {
            let mut inner = service.inner.lock().unwrap();
            let duration_rev = inner.active_revision(&short.scope, ReportKind::Duration);
            let recent_rev = inner.active_revision(&short.scope, ReportKind::RecentPlay);
            inner.pending = Some(PendingPlay::start(
                &short,
                duration_rev,
                recent_rev,
                Instant::now(),
                now_wall,
            ));
        }

        service.observe(&ApiEvent {
            version: 1,
            event_type: "player.position".into(),
            timestamp_ms: 1_500,
            data: json!({
                "sessionId": 1,
                "positionMs": 1_500,
                "lastSeekRevision": 0,
                "playbackState": "playing"
            }),
        });
        service.observe(&ApiEvent {
            version: 1,
            event_type: "player.transition".into(),
            timestamp_ms: 3_000,
            data: json!({
                "fromSessionId": 1,
                "reason": "completed"
            }),
        });

        let mut inner = service.inner.lock().unwrap();
        let pending = inner.pending.as_ref().unwrap();
        assert_eq!(pending.total_played_ms, 3_000);
        assert!(pending.completed);
        let batch = service.advance_locked(&mut inner, None, Instant::now(), now_wall + 3_000, 200);
        assert_eq!(batch.duration.unwrap().report.played_seconds, 3);
        assert_eq!(batch.recent.unwrap().report.song_id, 97_773);
    }

    #[test]
    fn caps_position_jumps() {
        let mut pending = PendingPlay::start(
            &active(1_000, PlaybackState::Playing),
            Some(1),
            None,
            Instant::now(),
            1_000,
        );
        pending.sample(
            &active(900_000, PlaybackState::Playing),
            Instant::now(),
            1_000,
        );
        assert_eq!(pending.played_ms, MAX_SAMPLE_DELTA_MS);
    }

    #[test]
    fn playing_to_paused_credits_final_tail_without_counting_subsequent_paused_samples() {
        let now = Instant::now();
        let mut pending = PendingPlay::start(
            &active(1_000, PlaybackState::Playing),
            Some(1),
            None,
            now,
            1_000,
        );
        pending.sample(&active(2_500, PlaybackState::Paused), now, 2_500);
        assert_eq!(pending.played_ms, 1_500);
        assert_eq!(pending.total_played_ms, 1_500);
        pending.sample(&active(5_000, PlaybackState::Paused), now, 5_000);
        assert_eq!(pending.played_ms, 1_500);
        assert_eq!(pending.total_played_ms, 1_500);
    }

    #[test]
    fn wall_clock_pause_delay_flushes_after_cpu_sleep() {
        let storage = StorageService::temporary();
        let service = PlayReportService::default();
        let scope = ProviderProfileKey::new("qqmusic", "work").unwrap();
        service
            .configure_storage(&storage, scope, 7, ReportKind::Duration, Some(true))
            .unwrap();

        let t0 = Instant::now();
        let mut inner = service.inner.lock().unwrap();
        assert!(service
            .advance_locked(
                &mut inner,
                Some(&active(0, PlaybackState::Playing)),
                t0,
                100_000,
                100
            )
            .is_empty());
        assert!(service
            .advance_locked(
                &mut inner,
                Some(&active(4_000, PlaybackState::Paused)),
                t0 + Duration::from_secs(4),
                104_000,
                104
            )
            .is_empty());
        // Monotonic Instant only advanced 2s (simulating suspend), wall clock advanced 12s.
        let batch = service.advance_locked(
            &mut inner,
            Some(&active(4_000, PlaybackState::Paused)),
            t0 + Duration::from_secs(6),
            116_000,
            116,
        );
        assert_eq!(batch.duration.unwrap().report.played_seconds, 4);
        assert_eq!(inner.pending.as_ref().unwrap().played_ms, 0);
        assert_eq!(
            inner.pending.as_ref().unwrap().paused_since_wall_ms,
            Some(116_000)
        );
    }

    #[test]
    fn audio_offload_deep_sleep_delta_uses_wall_clock_bound_without_truncating() {
        let now = Instant::now();
        let mut pending = PendingPlay::start(
            &active(10_000, PlaybackState::Playing),
            Some(1),
            None,
            now,
            10_000,
        );
        // Simulate waking after 45s of Audio Offload deep sleep.
        pending.sample(&active(55_000, PlaybackState::Playing), now, 55_000);
        assert_eq!(pending.played_ms, 45_000);
        assert_eq!(pending.total_played_ms, 45_000);

        // A jump far beyond wall elapsed is still bounded by wall_elapsed + 2s.
        pending.sample(&active(200_000, PlaybackState::Playing), now, 75_000);
        assert_eq!(pending.played_ms, 45_000 + 22_000);
    }

    #[test]
    fn non_destructive_flush_zeroes_played_ms_without_double_reporting() {
        let storage = StorageService::temporary();
        let service = PlayReportService::default();
        let scope = ProviderProfileKey::new("qqmusic", "work").unwrap();
        service
            .configure_storage(&storage, scope.clone(), 7, ReportKind::Duration, Some(true))
            .unwrap();
        service
            .configure_storage(&storage, scope, 7, ReportKind::RecentPlay, Some(true))
            .unwrap();

        let t0 = Instant::now();
        let mut inner = service.inner.lock().unwrap();
        let duration_rev = inner.active_revision(
            &active(0, PlaybackState::Playing).scope,
            ReportKind::Duration,
        );
        let recent_rev = inner.active_revision(
            &active(0, PlaybackState::Playing).scope,
            ReportKind::RecentPlay,
        );
        let mut pending = PendingPlay::start(
            &active(0, PlaybackState::Playing),
            duration_rev,
            recent_rev,
            t0,
            100_000,
        );
        pending.sample(
            &active(6_000, PlaybackState::Paused),
            t0 + Duration::from_secs(6),
            106_000,
        );
        let first = inner.build_non_destructive_flush(
            &mut pending,
            t0 + Duration::from_secs(6),
            106_000,
            106,
        );
        assert_eq!(first.duration.unwrap().report.played_seconds, 6);
        assert_eq!(first.recent.unwrap().report.song_id, 97_773);
        assert_eq!(pending.played_ms, 0);
        assert!(pending.recent_reported);

        // Flushing again without new playback emits nothing.
        let second = inner.build_non_destructive_flush(
            &mut pending,
            t0 + Duration::from_secs(8),
            108_000,
            108,
        );
        assert!(second.is_empty());

        // Resuming for 3s only reports the new 3s and does not resend recent play.
        pending.sample(
            &active(6_000, PlaybackState::Playing),
            t0 + Duration::from_secs(9),
            109_000,
        );
        pending.sample(
            &active(9_000, PlaybackState::Playing),
            t0 + Duration::from_secs(12),
            112_000,
        );
        let third = inner.build_non_destructive_flush(
            &mut pending,
            t0 + Duration::from_secs(12),
            112_000,
            112,
        );
        assert_eq!(third.duration.unwrap().report.played_seconds, 3);
        assert!(third.recent.is_none());
    }
}
