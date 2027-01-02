//! Android listening duration report (`imusic_tj`) and official recently-played
//! write (`music.musicasset.PlayRecentlyWrite/ReportPlayRecentlyInfo`).
use super::*;
use qqmusic_api::{
    models::play_report::PlayDurationReportRequest, CgiOptions, Credential, Platform, QmError,
};
use serde_json::{json, Value};
use yaqmc_provider_api::{
    PlayDurationReport, ProviderCommandError, ProviderResult, RecentPlayReport,
};

const PLAY_REPORT_VKEY_TTL_MS: u64 = 15 * 60 * 1_000;
const PLAY_REPORT_VKEY_CAPACITY: usize = 512;
const MAX_REPORTED_SECONDS: u64 = 86_400;
const RECENT_PLAY_MODULE: &str = "music.musicasset.PlayRecentlyWrite";
const RECENT_PLAY_METHOD: &str = "ReportPlayRecentlyInfo";

fn report_error(code: impl Into<String>, message: &'static str) -> ProviderCommandError {
    ProviderCommandError {
        code: code.into(),
        message: message.into(),
        retryable: false,
    }
}

fn qq_error_to_report_error(error: QQMusicError, message: &'static str) -> ProviderCommandError {
    report_error(error.code(), message)
}

fn map_qmapi_report_error(
    error: QmError,
    label: &'static str,
    song_id: u64,
) -> ProviderCommandError {
    let code = match &error {
        QmError::CredentialExpired(_) | QmError::CredentialInvalid(_) => "auth-expired".to_owned(),
        QmError::RateLimited => "rate-limited".to_owned(),
        QmError::SignatureRequired => "signature-required".to_owned(),
        QmError::Http { status, .. } => format!("http-{status}"),
        QmError::GlobalApi { code, .. } => {
            if *code == 1000 {
                "auth-expired".to_owned()
            } else {
                format!("cgi-{code}")
            }
        }
        QmError::CgiApi { code, .. } => {
            if *code == 1000 {
                "auth-expired".to_owned()
            } else {
                format!("cgi-{code}")
            }
        }
        QmError::Network(net) => match net.kind {
            qqmusic_api::NetworkErrorKind::Timeout => "timeout".to_owned(),
            qqmusic_api::NetworkErrorKind::Cancelled => "cancelled".to_owned(),
            _ => "network-error".to_owned(),
        },
        QmError::Protocol { .. } | QmError::Deserialize(_) | QmError::ApiData(_) => {
            "protocol-error".to_owned()
        }
        QmError::ValueError(_) => "invalid-request".to_owned(),
        _ => "outcome-unknown".to_owned(),
    };
    tracing::warn!(
        target: "qqmusic.play_report",
        report = label,
        song_id,
        error_code = %code,
        detail = %error,
        "play report request failed"
    );
    report_error(code, "play report request failed")
}

fn recent_play_write_comm(credential: &Credential) -> Value {
    let uin = credential.str_musicid();
    let gtk = qqmusic_api::hash33(&credential.musickey, 5381);
    json!({
        "ct": "11",
        "cv": 13_020_508,
        "v": 13_020_508,
        "tmeAppID": "qqmusic",
        "format": "json",
        "inCharset": "utf-8",
        "outCharset": "utf-8",
        "notice": 0,
        "needNewCode": 1,
        "platform": "yqq.json",
        "uid": uin,
        "qq": uin,
        "uin": uin,
        "loginUin": uin,
        "authst": credential.musickey,
        "tmeLoginType": credential.login_type.to_string(),
        "g_tk": gtk,
        "g_tk_new_20200303": gtk,
    })
}

fn check_recent_play_field(data: &Value, key: &str, code_prefix: &str) -> Result<(), String> {
    match data.get(key) {
        None | Some(Value::Null) => Ok(()),
        Some(value) => {
            let Some(code) = value.as_i64() else {
                return Err("invalid-response".to_owned());
            };
            if code == 0 {
                Ok(())
            } else {
                Err(format!("{code_prefix}-{code}"))
            }
        }
    }
}

fn validate_recent_play_reply(code: i64, data: &Value) -> Result<(), String> {
    if code != 0 {
        return Err(if code == 1000 {
            "auth-expired".to_owned()
        } else {
            format!("cgi-{code}")
        });
    }
    check_recent_play_field(data, "ret", "ret")?;
    check_recent_play_field(data, "code", "data-code")?;
    check_recent_play_field(data, "subcode", "subcode")?;
    Ok(())
}

impl QQMusicClient {
    /// Remember the short-lived `vkey` from a resolved playback URL so a later
    /// listening report can attach it without resolving the source again.
    pub(super) fn remember_play_report_vkey(&self, track_id: &str, url: &str) {
        let Ok(parsed) = reqwest::Url::parse(url) else {
            return;
        };
        let Some(vkey) = parsed
            .query_pairs()
            .find(|(key, _)| key == "vkey")
            .map(|(_, value)| value.into_owned())
        else {
            return;
        };
        if vkey.is_empty() || vkey.len() > 4_096 {
            return;
        }
        let mut cache = self
            .play_report_vkeys
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        if cache.len() >= PLAY_REPORT_VKEY_CAPACITY {
            cache.clear();
        }
        cache.insert(track_id.to_owned(), (vkey, unix_timestamp_ms()));
    }

    fn play_report_vkey(&self, track_id: &str) -> String {
        let mut cache = self
            .play_report_vkeys
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        let now = unix_timestamp_ms();
        let value = cache.get(track_id).and_then(|(vkey, at)| {
            (now.saturating_sub(*at) <= PLAY_REPORT_VKEY_TTL_MS).then(|| vkey.clone())
        });
        if value.is_none() {
            cache.remove(track_id);
        }
        value.unwrap_or_default()
    }
}

impl QQMusicService {
    async fn resolve_report_song_id(
        &self,
        track_id: &str,
        song_id: u64,
    ) -> Result<u64, ProviderCommandError> {
        if song_id > 0 {
            return Ok(song_id);
        }
        self.account
            .numeric_id_for(track_id)
            .await
            .filter(|id| *id > 0)
            .ok_or_else(|| report_error("missing-song-id", "song numeric id is unavailable"))
    }

    /// Publish one track's listened duration to the Android stat gateway.
    pub(crate) async fn publish_play_duration_report(
        &self,
        report: &PlayDurationReport,
    ) -> ProviderResult<()> {
        let context = self
            .auth
            .capture_account_context()
            .await
            .map_err(|error| qq_error_to_report_error(error, "account context unavailable"))?;
        self.prepare_playback_session(context.epoch.generation);
        if report.played_seconds == 0 || report.played_seconds > MAX_REPORTED_SECONDS {
            return Err(report_error("invalid-request", "invalid played duration"));
        }
        if context.epoch.generation != report.account_generation {
            return Err(report_error("cancelled", "account generation changed"));
        }
        let song_id = self
            .resolve_report_song_id(&report.track_id, report.song_id)
            .await?;
        let song_id_i64 = i64::try_from(song_id)
            .map_err(|_| report_error("invalid-request", "song id out of range"))?;
        let mut request = PlayDurationReportRequest::new(
            song_id_i64,
            report.played_seconds,
            report.audio_duration_ms,
        );
        request.vkey = self.client.play_report_vkey(&report.track_id);
        request.co_singer = report.co_singer.clone();
        let credential = crate::qmapi::credential::credential_from_session(&context.session)
            .map_err(|error| qq_error_to_report_error(error, "account credential unavailable"))?;
        let client = &self.device_playback_client;
        self.auth
            .ensure_current(&context.epoch)
            .await
            .map_err(|error| qq_error_to_report_error(error, "account generation changed"))?;
        let write = client.play_report.report_play_duration(
            &request,
            &credential,
            context.cancellation.clone(),
        );
        let receipt = tokio::select! {
            biased;
            _ = context.cancellation.cancelled() => {
                return Err(report_error("cancelled", "listening duration report cancelled"));
            }
            result = write => {
                result.map_err(|error| map_qmapi_report_error(error, "imusic_tj", song_id))?
            }
        };
        self.auth
            .ensure_current(&context.epoch)
            .await
            .map_err(|_| report_error("cancelled", "account generation changed"))?;
        if !receipt.is_success() {
            tracing::warn!(
                target: "qqmusic.play_report",
                report = "imusic_tj",
                song_id,
                code = receipt.code,
                msg = %receipt.msg,
                "listening duration report rejected"
            );
            return Err(report_error(
                format!("code-{}", receipt.code),
                "listening duration report rejected",
            ));
        }
        tracing::debug!(
            target: "qqmusic.play_report",
            report = "imusic_tj",
            song_id,
            played_seconds = report.played_seconds,
            audio_duration_ms = report.audio_duration_ms,
            "listening duration report accepted"
        );
        self.persist_playback_device().map_err(|error| {
            qq_error_to_report_error(error, "failed to persist playback device")
        })?;
        Ok(())
    }

    /// Sync one track to QQ Music's official cloud "Recently Played" list.
    pub(crate) async fn publish_recent_play_report(
        &self,
        report: &RecentPlayReport,
    ) -> ProviderResult<()> {
        let context = self
            .auth
            .capture_account_context()
            .await
            .map_err(|error| qq_error_to_report_error(error, "account context unavailable"))?;
        if context.epoch.generation != report.account_generation {
            return Err(report_error("cancelled", "account generation changed"));
        }
        if report.played_at_sec == 0 {
            return Err(report_error("invalid-request", "invalid play timestamp"));
        }
        let song_id = self
            .resolve_report_song_id(&report.track_id, report.song_id)
            .await?;
        let credential = crate::qmapi::credential::credential_from_session(&context.session)
            .map_err(|error| qq_error_to_report_error(error, "account credential unavailable"))?;
        let param = json!({
            "data": [{
                "id": song_id.to_string(),
                "lastTime": report.played_at_sec,
                "listenCnt": 1,
                "type": 2,
            }]
        });
        let options = CgiOptions {
            comm: Some(recent_play_write_comm(&credential)),
            override_comm: true,
            preserve_bool: true,
            credential: Some(credential),
            platform: Some(Platform::Web),
            sign: false,
            require_login: true,
            retry: qqmusic_api::RetryClass::Write,
            cancellation: context.cancellation.clone(),
        };
        let write = self.device_playback_client.request_cgi(
            RECENT_PLAY_MODULE,
            RECENT_PLAY_METHOD,
            param,
            &options,
        );
        let reply = tokio::select! {
            biased;
            _ = context.cancellation.cancelled() => {
                return Err(report_error("cancelled", "recent play report cancelled"));
            }
            result = write => {
                result.map_err(|error| {
                    map_qmapi_report_error(error, RECENT_PLAY_METHOD, song_id)
                })?
            }
        };
        self.auth
            .ensure_current(&context.epoch)
            .await
            .map_err(|_| report_error("cancelled", "account generation changed"))?;
        if let Err(code) = validate_recent_play_reply(reply.code, &reply.data) {
            tracing::warn!(
                target: "qqmusic.play_report",
                report = RECENT_PLAY_METHOD,
                song_id,
                cgi_code = reply.code,
                ret = ?reply.data.get("ret"),
                data_code = ?reply.data.get("code"),
                subcode = ?reply.data.get("subcode"),
                error_code = %code,
                "official recent play report rejected"
            );
            return Err(report_error(code, "official recent play report rejected"));
        }
        tracing::debug!(
            target: "qqmusic.play_report",
            report = RECENT_PLAY_METHOD,
            song_id,
            played_at_sec = report.played_at_sec,
            ret = ?reply.data.get("ret"),
            "official recent play reported"
        );
        self.account.invalidate_recent_cache(&context).await;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::qqmusic::{
        auth::{
            AuthChallenge, AuthPollResult, QQMusicAuthProtocol, SessionRecord, ValidatedAccount,
        },
        cache::{AccountCache, ACCOUNT_CACHE_KIND},
        clock::ManualClock,
        transport::{RetryClass, TransportRequest, TransportResponse},
    };
    use std::sync::Mutex as StdMutex;
    use yaqmc_core::{credentials::MemoryCredentialStore, storage::StorageService};
    use yaqmc_provider_api::{
        AlbumSummary, ArtistSummary, Artwork, AudioQuality, ProviderTrackReference, Song,
        SongAvailability,
    };

    struct StubAuth;
    #[async_trait::async_trait]
    impl QQMusicAuthProtocol for StubAuth {
        async fn create_challenge(
            &self,
            _: CancellationToken,
        ) -> Result<AuthChallenge, QQMusicError> {
            Err(QQMusicError::UnsupportedOperation)
        }
        async fn poll_challenge(
            &self,
            _: &AuthChallenge,
            _: CancellationToken,
        ) -> Result<AuthPollResult, QQMusicError> {
            Err(QQMusicError::UnsupportedOperation)
        }
        async fn exchange_oauth_code(
            &self,
            _: OAuthLoginProvider,
            _: &str,
            _: CancellationToken,
        ) -> Result<SessionRecord, QQMusicError> {
            Err(QQMusicError::UnsupportedOperation)
        }
        async fn validate_session(
            &self,
            _: &SessionRecord,
            _: CancellationToken,
        ) -> Result<ValidatedAccount, QQMusicError> {
            Ok(ValidatedAccount {
                profile: account::AccountProfile {
                    avatar_url: None,
                    nickname: "Fixture".into(),
                    masked_identity: "1***1".into(),
                },
                entitlement: AccountEntitlement {
                    tier: EntitlementTier::Free,
                    membership: MembershipState::Active,
                    expires_at_ms: None,
                    secondary_entitlements: vec![],
                    permitted_qualities: vec![AudioQuality::Standard],
                    observed_maximum_quality: None,
                    restrictions: vec![],
                },
                encrypted_uin: None,
            })
        }
    }

    struct MockRecentTransport {
        requests: StdMutex<Vec<TransportRequest>>,
        response_body: StdMutex<Value>,
        status: StdMutex<reqwest::StatusCode>,
    }

    #[async_trait::async_trait]
    impl QqTransport for MockRecentTransport {
        async fn execute(
            &self,
            request: TransportRequest,
        ) -> Result<TransportResponse, QQMusicError> {
            let final_url = request.url.clone();
            self.requests.lock().unwrap().push(request);
            let body = serde_json::to_vec(&*self.response_body.lock().unwrap()).unwrap();
            let status = *self.status.lock().unwrap();
            Ok(TransportResponse {
                status,
                final_url,
                headers: reqwest::header::HeaderMap::new(),
                body,
            })
        }
    }

    async fn recent_fixture(
        response_body: Value,
    ) -> (
        Arc<QQMusicService>,
        Arc<MockRecentTransport>,
        Arc<StorageService>,
        OpaqueAccountScope,
        u64,
    ) {
        let storage = Arc::new(StorageService::temporary());
        let credentials = Arc::new(MemoryCredentialStore::default());
        let clock = Arc::new(ManualClock::new(1_800_000_000_000));
        let transport = Arc::new(MockRecentTransport {
            requests: StdMutex::new(Vec::new()),
            response_body: StdMutex::new(response_body),
            status: StdMutex::new(reqwest::StatusCode::OK),
        });
        let profile = ProviderProfileKey::new("qqmusic", "work").unwrap();
        let mut service = QQMusicService::new_with_runtime_for_profile(
            storage.clone(),
            credentials.clone(),
            PathBuf::new(),
            transport.clone(),
            clock.clone(),
            profile,
        )
        .unwrap();
        let auth = Arc::new(QQMusicAuthService::new(
            Arc::new(StubAuth),
            SpawnBlockingCredentialStore::new(credentials),
            clock.clone(),
            storage.clone(),
        ));
        service.account = Arc::new(QQMusicAccountService::new(
            transport.clone(),
            clock,
            storage.clone(),
            auth.clone(),
        ));
        service.auth = auth;
        let scope = OpaqueAccountScope::parse("a".repeat(32)).unwrap();
        service
            .auth
            .complete_confirmation(SessionRecord {
                version: 1,
                uin: "1000000001".into(),
                encrypted_uin: None,
                cookie_header: "uin=1000000001; qm_keyst=SYNTHETIC_KEY".into(),
                expires_at_ms: 1_800_000_600_000,
                account_cache_scope: scope.clone(),
                login_credential: None,
            })
            .await
            .unwrap();
        let generation = service.auth.generation();
        (Arc::new(service), transport, storage, scope, generation)
    }

    #[test]
    fn vkey_cache_reads_query_and_expires() {
        let client = QQMusicClient::new().expect("client");
        client.remember_play_report_vkey(
            "track",
            "https://cdn.example.invalid/song.flac?vkey=KEY123&guid=1",
        );
        assert_eq!(client.play_report_vkey("track"), "KEY123");
        assert_eq!(client.play_report_vkey("missing"), "");
        client
            .play_report_vkeys
            .lock()
            .unwrap()
            .insert("track".into(), ("OLD".into(), 0));
        assert_eq!(client.play_report_vkey("track"), "");
    }

    #[tokio::test]
    async fn recent_play_report_sends_expected_wire_payload_and_invalidates_cache() {
        let (service, transport, storage, scope, generation) = recent_fixture(json!({
            "code": 0,
            "req_0": { "code": 0, "data": { "ret": 0 } }
        }))
        .await;
        let recent_key = AccountCache::recent_key(&scope, None);
        storage
            .put_json(
                ACCOUNT_CACHE_KIND,
                &recent_key,
                &json!({"cached": true}),
                u64::MAX,
            )
            .unwrap();

        service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001ABC".into(),
                song_id: 97_773,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .expect("recent play report succeeds");

        let requests = transport.requests.lock().unwrap();
        assert_eq!(requests.len(), 1);
        let req = &requests[0];
        assert_eq!(req.retry, RetryClass::Write);
        assert_eq!(req.url.as_str(), "https://u.y.qq.com/cgi-bin/musicu.fcg");
        let payload: Value = serde_json::from_slice(req.body.as_ref().unwrap()).unwrap();
        assert_eq!(payload["req_0"]["module"], RECENT_PLAY_MODULE);
        assert_eq!(payload["req_0"]["method"], RECENT_PLAY_METHOD);
        assert_eq!(
            payload["req_0"]["param"],
            json!({
                "data": [{
                    "id": "97773",
                    "lastTime": 1_800_000_123u64,
                    "listenCnt": 1,
                    "type": 2,
                }]
            })
        );
        assert_eq!(payload["comm"]["ct"], "11");
        assert_eq!(payload["comm"]["uin"], "1000000001");
        assert_eq!(payload["comm"]["authst"], "SYNTHETIC_KEY");
        assert_eq!(payload["comm"]["platform"], "yqq.json");
        assert!(storage
            .get_json::<Value>(&recent_key, true)
            .unwrap()
            .is_none());
    }

    #[tokio::test]
    async fn recent_play_report_maps_rejection_and_generation_mismatch() {
        let (service, transport, _, _, generation) = recent_fixture(json!({
            "code": 0,
            "req_0": { "code": 0, "data": { "ret": 4001 } }
        }))
        .await;
        let err = service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001ABC".into(),
                song_id: 97_773,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .unwrap_err();
        assert_eq!(err.code, "ret-4001");

        *transport.response_body.lock().unwrap() = json!({
            "code": 0,
            "req_0": { "code": 1000, "data": {} }
        });
        let err = service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001ABC".into(),
                song_id: 97_773,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .unwrap_err();
        assert_eq!(err.code, "auth-expired");

        *transport.response_body.lock().unwrap() = json!({
            "code": 0,
            "req_0": { "code": -200, "data": {} }
        });
        let err = service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001ABC".into(),
                song_id: 97_773,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .unwrap_err();
        assert_eq!(err.code, "cgi--200");

        let err = service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001ABC".into(),
                song_id: 97_773,
                played_at_sec: 1_800_000_123,
                account_generation: generation + 1,
            })
            .await
            .unwrap_err();
        assert_eq!(err.code, "cancelled");
    }

    #[tokio::test]
    async fn recent_play_report_resolves_numeric_id_from_registry() {
        let (service, transport, _, _, generation) = recent_fixture(json!({
            "code": 0,
            "req_0": { "code": 0, "data": { "ret": 0 } }
        }))
        .await;
        let err = service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001MISSING".into(),
                song_id: 0,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .unwrap_err();
        assert_eq!(err.code, "missing-song-id");
        assert!(transport.requests.lock().unwrap().is_empty());

        let song = Song {
            id: "qqmusic:track:001KNOWN".into(),
            title: "Song".into(),
            subtitle: None,
            is_original: false,
            artists: vec![ArtistSummary {
                id: "artist".into(),
                name: "Artist".into(),
            }],
            album: AlbumSummary {
                id: "album".into(),
                title: "Album".into(),
            },
            artwork: Artwork {
                src: String::new(),
                alt: String::new(),
                dominant_color: String::new(),
                variants: Vec::new(),
            },
            duration_ms: 180_000,
            track_number: 1,
            is_favorite: false,
            quality: AudioQuality::Standard,
            availability: SongAvailability::Available,
            audio_formats: Vec::new(),
            unavailable_qualities: Vec::new(),
            playback_capability: None,
            provider: Some(ProviderTrackReference {
                provider_id: "qqmusic".into(),
                origin_provider_id: None,
                profile_id: "work".into(),
                track_id: "001KNOWN".into(),
                numeric_id: Some(55_667),
                album_id: None,
                media_id: None,
            }),
        };
        service.account.remember_songs(std::iter::once(&song)).await;

        service
            .publish_recent_play_report(&RecentPlayReport {
                track_id: "001KNOWN".into(),
                song_id: 0,
                played_at_sec: 1_800_000_123,
                account_generation: generation,
            })
            .await
            .expect("registry fallback succeeds");
        let requests = transport.requests.lock().unwrap();
        assert_eq!(requests.len(), 1);
        let payload: Value = serde_json::from_slice(requests[0].body.as_ref().unwrap()).unwrap();
        assert_eq!(payload["req_0"]["param"]["data"][0]["id"], "55667");
    }
}
