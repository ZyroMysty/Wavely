//! YouTube Music: Anmeldung, Bibliothek und Suche über RustyPipe,
//! Audio-Streams über yt-dlp (siehe ytdlp.rs).

use std::{
    collections::HashMap,
    time::{Duration, Instant},
};

use rustypipe::{
    client::RustyPipe,
    model::{AlbumItem, MusicPlaylistItem, Thumbnail, TrackItem},
    param::{Country, Language},
};
use serde::{Deserialize, Serialize};
use tokio::sync::Mutex;

use crate::services::ytdlp::YtDlp;

const LOGIN_URL: &str = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F";
/// Sonder-ID für „Lieblingssongs“
const LIKED_ID: &str = "LM";
/// Obergrenze beim Nachladen langer Playlists
const MAX_TRACKS: usize = 2000;
/// Größe der Stücke, in denen die Audiodatei an den Player geht
const CHUNK_SIZE: u64 = 1024 * 1024;
/// Stream-URLs sind ca. 6 Stunden gültig; etwas früher erneuern
const STREAM_MAX_AGE: Duration = Duration::from_secs(4 * 60 * 60);

#[derive(Clone)]
pub struct StreamInfo {
    pub url: String,
    pub size: u64,
    pub mime: String,
    /// Header, die YouTube für diese URL erwartet (v. a. User-Agent)
    pub headers: Vec<(String, String)>,
    pub fetched: Instant,
}

pub struct Ytm {
    pub rp: RustyPipe,
    /// Markierungsdatei: angemeldet (damit der Status auch ohne Internet bekannt ist)
    pub login_marker: std::path::PathBuf,
    pub ytdlp: YtDlp,
    pub http: reqwest::Client,
    pub streams: Mutex<HashMap<String, StreamInfo>>,
    /// Songs, deren Stream-Adresse gerade geholt wird: Wer dieselbe braucht, wartet darauf
    /// (z. B. auf den vorbereiteten Song springen), statt yt-dlp ein zweites Mal zu starten
    pub loading: Mutex<HashMap<String, std::sync::Arc<Mutex<()>>>>,
    /// Signatur-Zeitstempel des aktuellen YouTube-Players (für die Verlaufs-Meldung)
    pub sts: Mutex<Option<(u64, Instant)>>,
    /// Aufrufzahlen für „KI-Songs ausblenden“ (bis zum Beenden gemerkt)
    pub views: Mutex<HashMap<String, u64>>,
}

impl Ytm {
    pub fn new(paths: &crate::host::Paths, ytdlp: YtDlp) -> Result<Self, String> {
        let dir = paths.data.join("ytm");
        std::fs::create_dir_all(&dir).map_err(err)?;
        let rp = RustyPipe::builder()
            .storage_dir(&dir)
            .lang(Language::De)
            .country(Country::De)
            .build()
            .map_err(err)?;
        let login_marker = dir.join("logged_in");
        Ok(Self {
            login_marker,
            rp,
            ytdlp,
            // Hängende Verbindungen abbrechen, damit ein neuer Versuch möglich ist
            http: reqwest::Client::builder().connect_timeout(Duration::from_secs(8)).read_timeout(Duration::from_secs(20)).build().map_err(err)?,
            streams: Mutex::new(HashMap::new()),
            loading: Mutex::new(HashMap::new()),
            sts: Mutex::new(None),
            views: Mutex::new(HashMap::new()),
        })
    }

    async fn stream_info(&self, id: &str, refresh: bool) -> Result<StreamInfo, String> {
        let asked = Instant::now();
        // Beim Erneuern zählt nur eine Adresse, die nach dieser Anfrage geholt wurde
        let usable = |info: &StreamInfo| if refresh { info.fetched > asked } else { info.fetched.elapsed() < STREAM_MAX_AGE };
        if let Some(info) = self.streams.lock().await.get(id).filter(|i| usable(i)) {
            return Ok(info.clone());
        }
        let turn = self.loading.lock().await.entry(id.to_string()).or_default().clone();
        let _turn = turn.lock().await;
        if let Some(info) = self.streams.lock().await.get(id).filter(|i| usable(i)) {
            return Ok(info.clone());
        }
        // Sperre der Adressen nicht während yt-dlp läuft halten (dauert ein paar Sekunden)
        let audio = self.ytdlp.audio(id).await;
        self.loading.lock().await.remove(id);
        let audio = audio?;
        let info = StreamInfo {
            url: audio.url,
            size: audio.size,
            mime: audio.mime,
            headers: audio.headers,
            fetched: Instant::now(),
        };
        self.streams.lock().await.insert(id.to_string(), info.clone());
        Ok(info)
    }

    /// „signatureTimestamp“ aus dem aktuellen Player-Skript von YouTube Music. Ohne diesen Wert lehnt
    /// YouTube angemeldete Player-Anfragen inzwischen ab („The page needs to be reloaded“).
    async fn signature_timestamp(&self) -> Result<u64, String> {
        if let Some((sts, fetched)) = *self.sts.lock().await {
            if fetched.elapsed() < Duration::from_secs(6 * 60 * 60) {
                return Ok(sts);
            }
        }
        const UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36";
        let html = self.http.get("https://music.youtube.com/").header("User-Agent", UA).send().await.map_err(err)?.text().await.map_err(err)?;
        let js_path = html
            .split("\"jsUrl\":\"")
            .nth(1)
            .and_then(|rest| rest.split('"').next())
            .ok_or("YouTube-Player nicht gefunden")?;
        let code = self
            .http
            .get(format!("https://music.youtube.com{js_path}"))
            .header("User-Agent", UA)
            .send()
            .await
            .map_err(err)?
            .text()
            .await
            .map_err(err)?;
        let sts = ["signatureTimestamp:", "signatureTimestamp="]
            .iter()
            .find_map(|marker| {
                let pos = code.find(marker)? + marker.len();
                code[pos..].chars().take_while(|c| c.is_ascii_digit()).collect::<String>().parse::<u64>().ok()
            })
            .ok_or("Signatur-Zeitstempel nicht gefunden")?;
        *self.sts.lock().await = Some((sts, Instant::now()));
        Ok(sts)
    }

    pub fn rp(&self) -> &RustyPipe {
        &self.rp
    }

    pub async fn update_tools(&self) {
        self.ytdlp.update_if_due().await;
    }

    /// Holt die Stream-Adresse schon vorab, damit der nächste Song sofort startet.
    pub async fn prefetch(&self, id: &str) {
        let _ = self.stream_info(id, false).await;
    }

    /// Lädt `len` Bytes der Audiodatei ab `start`. Ergebnis: Daten und Gesamtgröße.
    pub async fn fetch(&self, id: &str, start: u64, len: u64) -> Result<(Vec<u8>, u64), String> {
        let (mut refused, mut dropped) = (0, 0);
        let mut refresh = false;
        loop {
            let info = self.stream_info(id, refresh).await?;
            if info.size > 0 && start >= info.size {
                return Ok((Vec::new(), info.size));
            }
            let mut end = start + len.min(CHUNK_SIZE) - 1;
            if info.size > 0 {
                end = end.min(info.size - 1);
            }
            match self.fetch_part(&info, start, end).await {
                Ok(part) => return Ok(part),
                // Abgelaufen oder gesperrt: frische URL ohne Premium holen. Mit Anmeldung nimmt
                // yt-dlp den TV-Client, dessen Adressen Wavely selbst nicht laden darf
                Err(PartError::Refused) => {
                    refused += 1;
                    if refused == 1 {
                        self.ytdlp.mark_premium_failed();
                    }
                    if refused == 3 {
                        return Err("YouTube hat den Song nicht freigegeben (HTTP 403, auch mit neuer Adresse)".into());
                    }
                    refresh = true;
                }
                // Verbindung abgebrochen: erst dieselbe Adresse nochmal, dann eine frische (führt
                // meist zu einem anderen YouTube-Server). Ohne Internet bringt beides nichts.
                Err(PartError::Dropped(e)) => {
                    dropped += 1;
                    if dropped == 3 || (dropped == 2 && !crate::problem::internet_ok().await) {
                        return Err(e);
                    }
                    refresh = dropped == 2;
                    tokio::time::sleep(Duration::from_millis(300)).await;
                }
                Err(PartError::Other(e)) => return Err(e),
            }
        }
    }

    /// Ein Stück einer Stream-Adresse laden (ein Versuch)
    async fn fetch_part(&self, info: &StreamInfo, start: u64, end: u64) -> Result<(Vec<u8>, u64), PartError> {
        let mut request = self.http.get(&info.url);
        for (name, value) in &info.headers {
            request = request.header(name, value);
        }
        let response = request.header(reqwest::header::RANGE, format!("bytes={start}-{end}")).send().await.map_err(dropped)?;
        let status = response.status();
        if status == reqwest::StatusCode::FORBIDDEN || status == reqwest::StatusCode::GONE {
            return Err(PartError::Refused);
        }
        if !status.is_success() {
            return Err(PartError::Other(format!("YouTube liefert den Song gerade nicht (HTTP {})", status.as_u16())));
        }
        let total = response
            .headers()
            .get(reqwest::header::CONTENT_RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.rsplit('/').next())
            .and_then(|v| v.parse().ok())
            .unwrap_or(info.size);
        let bytes = response.bytes().await.map_err(dropped)?;
        Ok((bytes.to_vec(), total))
    }

    /// Dateiendung für den Decoder („webm“ oder „m4a“)
    pub async fn stream_hint(&self, id: &str) -> Option<&'static str> {
        let info = self.stream_info(id, false).await.ok()?;
        Some(if info.mime.contains("mp4") { "m4a" } else { "webm" })
    }
}

/// Warum ein Stück nicht geladen werden konnte
enum PartError {
    /// YouTube verweigert die Adresse (403/410)
    Refused,
    /// Verbindung nicht zustande gekommen oder abgebrochen
    Dropped(String),
    Other(String),
}

/// Verbindungsfehler ohne Adresse, dafür mit dem eigentlichen Grund (den zeigt reqwest selbst nicht)
fn dropped(e: reqwest::Error) -> PartError {
    let e = e.without_url();
    let mut text = format!("YouTube-Verbindung abgebrochen: {e}");
    let mut source = std::error::Error::source(&e);
    while let Some(cause) = source {
        text.push_str(&format!(": {cause}"));
        source = cause.source();
    }
    PartError::Dropped(text)
}

fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}

fn best_thumbnail(thumbs: &[Thumbnail]) -> Option<String> {
    thumbs.iter().max_by_key(|t| t.width).map(|t| t.url.clone())
}

// --- Datentypen für die Oberfläche ---------------------------------------

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtTrack {
    pub id: String,
    pub title: String,
    pub artist: Option<String>,
    /// Einzelne Künstler mit Kanal-ID, damit man sie anklicken kann
    pub artists: Vec<YtArtistRef>,
    pub album: Option<String>,
    pub album_id: Option<String>,
    pub duration: f64,
    pub artwork_url: Option<String>,
    pub url: String,
    /// Aufrufe, falls YouTube sie in der Liste mitliefert (sonst siehe `hide_ai`)
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub views: Option<u64>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtArtistRef {
    pub id: Option<String>,
    pub name: String,
}

impl From<TrackItem> for YtTrack {
    fn from(t: TrackItem) -> Self {
        let artist = t.artists.iter().map(|a| a.name.as_str()).collect::<Vec<_>>().join(", ");
        let mut artists: Vec<YtArtistRef> = t
            .artists
            .into_iter()
            .map(|a| YtArtistRef { id: a.id, name: a.name })
            .collect();
        // Hauptkünstler-ID nachtragen, falls YouTube sie nur separat liefert
        if let (Some(first), Some(id)) = (artists.first_mut(), t.artist_id) {
            first.id.get_or_insert(id);
        }
        Self {
            url: format!("https://music.youtube.com/watch?v={}", t.id),
            artwork_url: best_thumbnail(&t.cover),
            id: t.id,
            title: t.name,
            artist: (!artist.is_empty()).then_some(artist),
            artists,
            album_id: t.album.as_ref().map(|a| a.id.clone()),
            album: t.album.map(|a| a.name),
            duration: t.duration.unwrap_or(0) as f64,
            views: t.view_count,
        }
    }
}

/// Playlist oder Album als Kachel
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtCollection {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub subtitle: Option<String>,
    pub artwork_url: Option<String>,
    /// Eigene Playlist, zu der man Songs hinzufügen kann
    pub editable: bool,
}

impl From<MusicPlaylistItem> for YtCollection {
    fn from(p: MusicPlaylistItem) -> Self {
        // Eigene Playlists: normale Playlist-ID („PL…“, nicht z. B. Recaps „LR…“ oder Likes „LM“),
        // kein fremder Kanal und nicht von YouTube Music selbst erstellt
        let editable = p.id.starts_with("PL") && !p.from_ytm && p.channel.is_none();
        Self {
            editable,
            subtitle: p.channel.map(|c| c.name),
            artwork_url: best_thumbnail(&p.thumbnail),
            id: p.id,
            kind: "playlist".into(),
            title: p.name,
        }
    }
}

impl From<AlbumItem> for YtCollection {
    fn from(a: AlbumItem) -> Self {
        let artist = a.artists.iter().map(|a| a.name.as_str()).collect::<Vec<_>>().join(", ");
        let subtitle = match a.year {
            Some(year) if !artist.is_empty() => Some(format!("{artist} · {year}")),
            Some(year) => Some(year.to_string()),
            None => (!artist.is_empty()).then_some(artist),
        };
        Self {
            artwork_url: best_thumbnail(&a.cover),
            id: a.id,
            kind: "album".into(),
            title: a.name,
            subtitle,
            editable: false,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtCollectionDetail {
    #[serde(flatten)]
    pub info: YtCollection,
    pub tracks: Vec<YtTrack>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct YtLibrary {
    pub playlists: Vec<YtCollection>,
    pub albums: Vec<YtCollection>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct YtSearch {
    pub tracks: Vec<YtTrack>,
    pub albums: Vec<YtCollection>,
    pub playlists: Vec<YtCollection>,
}

// --- Anmeldung -----------------------------------------------------------

pub async fn ytm_status(ytm: &Ytm) -> Result<bool, String> {
    if ytm.login_marker.exists() {
        return Ok(true);
    }
    // Ältere Anmeldungen ohne Markierung einmal online prüfen
    let logged_in = ytm.rp.user_auth_check_cookie().await.is_ok();
    if logged_in {
        let _ = std::fs::write(&ytm.login_marker, b"");
    }
    Ok(logged_in)
}

pub async fn ytm_logout(ytm: &Ytm) -> Result<(), String> {
    let _ = ytm.rp.user_auth_remove_cookie().await;
    let _ = std::fs::remove_file(&ytm.login_marker);
    Ok(())
}

// --- Bibliothek & Suche --------------------------------------------------

pub async fn ytm_library(ytm: &Ytm) -> Result<YtLibrary, String> {
    let query = ytm.rp.query();
    let (playlists, albums) = tokio::join!(
        async {
            let mut p = query.music_saved_playlists().await?;
            p.extend_limit(&query, 500).await?;
            Ok::<_, rustypipe::error::Error>(p.items)
        },
        async {
            let mut p = query.music_saved_albums().await?;
            p.extend_limit(&query, 500).await?;
            Ok::<_, rustypipe::error::Error>(p.items)
        },
    );
    let library = YtLibrary {
        playlists: playlists.map_err(err)?.into_iter().map(Into::into).collect(),
        albums: albums.map_err(err)?.into_iter().map(Into::into).collect(),
    };
    // Ist die Anmeldung abgelaufen, meldet YouTube keinen Fehler, sondern schickt leere Listen
    if library.playlists.is_empty() && library.albums.is_empty() && ytm_signed_in(ytm).await == Some(false) {
        return Err(LOGIN_EXPIRED.into());
    }
    Ok(library)
}

/// Fehlertext bei abgelaufener Anmeldung (`problem::classify` erkennt ihn)
const LOGIN_EXPIRED: &str = "Anmeldung abgelaufen";

/// Gilt die Anmeldung bei YouTube noch? `None`: nicht feststellbar (z. B. kein Internet)
pub async fn ytm_signed_in(ytm: &Ytm) -> Option<bool> {
    match yt_request(ytm, "account/account_menu", serde_json::json!({})).await {
        Ok(_) => Some(true),
        Err(e) => (crate::problem::classify(&e) == crate::problem::Cause::LoginExpired).then_some(false),
    }
}

/// YouTube nennt in jeder Antwort, ob die Anfrage angemeldet war („logged_in“: 0 oder 1)
fn signed_out(response: &serde_json::Value) -> bool {
    response["responseContext"]["serviceTrackingParams"].as_array().is_some_and(|services| {
        services
            .iter()
            .filter_map(|s| s["params"].as_array())
            .flatten()
            .any(|p| p["key"] == "logged_in" && p["value"] == "0")
    })
}

pub async fn ytm_collection(
    ytm: &Ytm,
    kind: String,
    id: String,
) -> Result<YtCollectionDetail, String> {
    let query = ytm.rp.query();

    if kind == "album" {
        let album = query.music_album(&id).await.map_err(err)?;
        let artist = album.artists.iter().map(|a| a.name.as_str()).collect::<Vec<_>>().join(", ");
        let album_name = album.name.clone();
        let album_id = album.id.clone();
        return Ok(YtCollectionDetail {
            info: YtCollection {
                id: album.id,
                kind: "album".into(),
                title: album.name,
                subtitle: (!artist.is_empty()).then_some(artist),
                artwork_url: best_thumbnail(&album.cover),
                editable: false,
            },
            // Album-Tracks haben oft kein Cover/Album gesetzt – vom Album übernehmen
            tracks: album
                .tracks
                .into_iter()
                .map(|t| {
                    let mut track = YtTrack::from(t);
                    track.album.get_or_insert_with(|| album_name.clone());
                    track.album_id.get_or_insert_with(|| album_id.clone());
                    if track.artwork_url.is_none() {
                        track.artwork_url = best_thumbnail(&album.cover);
                    }
                    track
                })
                .collect(),
        });
    }

    // Öffentliche Playlists gehen ohne Anmeldung; private findet YouTube nur mit Anmeldung
    let (query, playlist) = if id == LIKED_ID {
        let playlist = query.music_liked_tracks().await;
        (query, playlist)
    } else {
        match query.music_playlist(&id).await {
            Ok(playlist) => (query, Ok(playlist)),
            Err(_) => {
                let query = ytm.rp.query().authenticated();
                let playlist = query.music_playlist(&id).await;
                (query, playlist)
            }
        }
    };
    let mut playlist = match playlist {
        Ok(playlist) => playlist,
        // Eigene Playlists findet YouTube nur mit gültiger Anmeldung
        Err(_) if ytm.login_marker.exists() && ytm_signed_in(ytm).await == Some(false) => return Err(LOGIN_EXPIRED.into()),
        Err(e) => return Err(err(e)),
    };
    playlist.tracks.extend_limit(&query, MAX_TRACKS).await.map_err(err)?;

    Ok(YtCollectionDetail {
        info: YtCollection {
            id: playlist.id,
            kind: "playlist".into(),
            title: playlist.name,
            subtitle: playlist.channel.map(|c| c.name),
            artwork_url: best_thumbnail(&playlist.thumbnail),
            // Wird in der Oberfläche aus der Bibliothek übernommen
            editable: false,
        },
        tracks: playlist.tracks.items.into_iter().map(Into::into).collect(),
    })
}

pub async fn ytm_search(ytm: &Ytm, query: String) -> Result<YtSearch, String> {
    let q = ytm.rp.query();
    let (tracks, albums, playlists) = tokio::join!(
        q.music_search_tracks(&query),
        q.music_search_albums(&query),
        q.music_search_playlists(&query, false),
    );
    Ok(YtSearch {
        tracks: tracks.map_err(err)?.items.items.into_iter().map(Into::into).collect(),
        albums: albums.map(|r| r.items.items.into_iter().map(Into::into).collect()).unwrap_or_default(),
        playlists: playlists.map(|r| r.items.items.into_iter().map(Into::into).collect()).unwrap_or_default(),
    })
}

pub async fn ytm_prefetch(ytm: &Ytm, id: String) -> Result<(), String> {
    ytm.prefetch(&id).await;
    Ok(())
}

/// Audioqualität für Streaming und Downloads setzen. yt-dlp bekommt die YouTube-Anmeldung als
/// Cookie-Datei: für „Premium“ (256 kbit) und für Ab-18-Songs (nur mit Anmeldung abspielbar).
pub async fn set_audio_quality(
    ytm: &Ytm,
    stream: crate::services::ytdlp::Quality,
    download: crate::services::ytdlp::Quality,
) -> Result<(), String> {
    let path = ytm.login_marker.with_file_name("cookies.txt");
    let cookies = match ytm.rp.user_auth_cookie_header() {
        Some((header, _)) => {
            // Netscape-Format, wie yt-dlp es erwartet
            let expires = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0)
                + 365 * 86_400;
            let mut text = String::from("# Netscape HTTP Cookie File\n");
            for pair in header.split(';').map(str::trim).filter(|p| !p.is_empty()) {
                if let Some((name, value)) = pair.split_once('=') {
                    text.push_str(&format!(".youtube.com\tTRUE\t/\tTRUE\t{expires}\t{name}\t{value}\n"));
                }
            }
            std::fs::write(&path, text).map_err(err)?;
            Some(path)
        }
        None => {
            let _ = std::fs::remove_file(&path);
            None
        }
    };
    ytm.ytdlp.set_quality(stream, download, cookies);
    // Schon ermittelte Stream-Adressen gelten für die alte Qualität
    ytm.streams.lock().await.clear();
    Ok(())
}

/// „Radio“ zu einem Song: ähnliche Titel, die YouTube Music danach spielen würde.
pub async fn ytm_radio(ytm: &Ytm, id: String) -> Result<Vec<YtTrack>, String> {
    let radio = ytm.rp.query().music_radio_track(&id).await.map_err(err)?;
    Ok(radio
        .items
        .into_iter()
        .filter(|t| t.id != id)
        .map(Into::into)
        .collect())
}

// --- KI-Songs ausblenden -------------------------------------------------

/// Unter so vielen Aufrufen gilt ein Song als KI-Song
const AI_MIN_VIEWS: u64 = 10_000;
/// So viele Aufrufzahlen gleichzeitig abfragen
const AI_PARALLEL: usize = 8;

/// YouTube kennzeichnet KI-Songs (noch) nicht in den Daten, die Wavely bekommt. Deshalb:
/// „KI“, „AI“, „A.I.“, „Suno“ oder „Udio“ als eigenes Wort in Titel, Künstler oder Album.
/// „KI“ und „AI“ nur großgeschrieben, damit z. B. die Sängerin „Ai“ nicht verschwindet.
fn ai_name(t: &YtTrack) -> bool {
    let texts = std::iter::once(t.title.as_str())
        .chain(t.artist.as_deref())
        .chain(t.album.as_deref())
        .chain(t.artists.iter().map(|a| a.name.as_str()));
    texts.into_iter().any(|text| {
        text.contains("A.I.")
            || text.split(|c: char| !c.is_alphanumeric()).any(|word| {
                word == "KI" || word == "AI" || word.eq_ignore_ascii_case("suno") || word.eq_ignore_ascii_case("udio")
            })
    })
}

/// Video-Version eines Songs (Schalter „Song / Video“ in YouTube Music), falls es eine gibt.
/// YouTube Music verrät das Gegenstück ohne Anmeldung nicht, deshalb über die Video-Suche:
/// gleicher Titel, gleicher Künstler und ähnliche Länge.
pub async fn video_version(ytm: &Ytm, id: &str, title: &str, artists: &[String], duration: f64) -> Option<String> {
    let query = format!("{title} {}", artists.first().map(String::as_str).unwrap_or(""));
    let result = ytm.rp.query().music_search_videos(query.trim()).await.ok()?;
    pick_video(&result.items.items, id, title, artists, duration)
}

/// Angemeldet: Gegenstück aus der Warteschlangen-Antwort von „next“ (wie der Schalter „Song / Video“)
pub async fn video_counterpart(ytm: &Ytm, id: &str) -> Option<String> {
    let body = serde_json::json!({ "videoId": id, "enablePersistentPlaylistPanel": true, "isAudioOnly": true, "tunerSettingValue": "AUTOMIX_SETTING_NORMAL" });
    let json = yt_request(ytm, "next", body).await.ok()?;
    find_counterpart(&json, id)
}

/// Sucht den Eintrag des Songs `id` und liefert die Video-ID seines Gegenstücks
fn find_counterpart(value: &serde_json::Value, id: &str) -> Option<String> {
    match value {
        serde_json::Value::Object(map) => {
            if let Some(wrapper) = map.get("playlistPanelVideoWrapperRenderer") {
                if wrapper["primaryRenderer"]["playlistPanelVideoRenderer"]["videoId"].as_str() == Some(id) {
                    return wrapper["counterpart"]
                        .as_array()?
                        .iter()
                        .filter_map(|c| c["counterpartRenderer"]["playlistPanelVideoRenderer"]["videoId"].as_str())
                        .find(|v| *v != id)
                        .map(str::to_string);
                }
            }
            map.values().find_map(|v| find_counterpart(v, id))
        }
        serde_json::Value::Array(list) => list.iter().find_map(|v| find_counterpart(v, id)),
        _ => None,
    }
}

/// Titel ohne Klammerzusätze wie „(feat. …)“ oder „[Official Video]“, klein und ohne Satzzeichen
fn plain_title(title: &str) -> String {
    let mut out = String::new();
    let mut depth = 0;
    for c in title.chars() {
        match c {
            '(' | '[' => depth += 1,
            ')' | ']' => depth = (depth - 1).max(0),
            _ if depth == 0 => out.push(c),
            _ => {}
        }
    }
    let lower = out.to_lowercase();
    let lower = lower.split(" - ").last().unwrap_or(&lower).to_string();
    lower.chars().filter(|c| c.is_alphanumeric() || c.is_whitespace()).collect::<String>().split_whitespace().collect::<Vec<_>>().join(" ")
}

fn pick_video(items: &[TrackItem], id: &str, title: &str, artists: &[String], duration: f64) -> Option<String> {
    let want = plain_title(title);
    if want.is_empty() {
        return None;
    }
    let artists: Vec<String> = artists.iter().map(|a| a.to_lowercase()).collect();
    items
        .iter()
        .filter(|v| v.id != id)
        .find(|v| {
            let name = plain_title(&v.name);
            let same_title = name == want || name.contains(&want);
            let same_artist = v.artists.iter().any(|a| artists.contains(&a.name.to_lowercase()))
                || artists.iter().any(|a| v.name.to_lowercase().contains(a.as_str()));
            // Musikvideos sind oft etwas länger (Intro, Abspann)
            let similar_length = match v.duration {
                Some(d) if duration > 0.0 => (d as f64 - duration).abs() <= 120.0,
                _ => true,
            };
            same_title && same_artist && similar_length
        })
        .map(|v| v.id.clone())
}

/// Aufrufe eines Videos (None, wenn YouTube nicht antwortet)
async fn view_count(ytm: &Ytm, id: &str) -> Option<u64> {
    if let Some(&views) = ytm.views.lock().await.get(id) {
        return Some(views);
    }
    let raw = ytm
        .rp
        .query()
        .raw(rustypipe::client::ClientType::DesktopMusic, "player", &serde_json::json!({ "videoId": id }))
        .await
        .ok()?;
    let json: serde_json::Value = serde_json::from_str(&raw).ok()?;
    let views = json["videoDetails"]["viewCount"].as_str()?.parse().ok()?;
    ytm.views.lock().await.insert(id.to_string(), views);
    Some(views)
}

/// Entfernt mutmaßliche KI-Songs (Name oder unter 10.000 Aufrufen). Ist die Aufrufzahl nicht
/// zu bekommen, bleibt der Song – lieber einmal zu viel anzeigen als echte Musik verstecken.
pub async fn hide_ai(ytm: &Ytm, tracks: Vec<YtTrack>) -> Vec<YtTrack> {
    use futures::StreamExt;
    futures::stream::iter(tracks.into_iter().filter(|t| !ai_name(t)))
        .map(|t| async move {
            let views = match t.views {
                Some(v) => Some(v),
                None => view_count(ytm, &t.id).await,
            };
            views.is_none_or(|v| v >= AI_MIN_VIEWS).then_some(t)
        })
        .buffered(AI_PARALLEL)
        .filter_map(|t| async move { t })
        .collect()
        .await
}

// --- Konto & Bearbeiten (inoffizielle YouTube-Music-Schnittstellen) ------

/// Angemeldete Anfrage an YouTube Music; liefert die Antwort als JSON.
async fn yt_request(ytm: &Ytm, endpoint: &str, body: serde_json::Value) -> Result<serde_json::Value, String> {
    let raw = ytm
        .rp
        .query()
        .authenticated()
        .raw(rustypipe::client::ClientType::DesktopMusic, endpoint, &body)
        .await
        .map_err(err)?;
    let response = serde_json::from_str(&raw).map_err(err)?;
    if signed_out(&response) {
        return Err(LOGIN_EXPIRED.into());
    }
    Ok(response)
}

fn text_of(value: &serde_json::Value) -> Option<String> {
    value["runs"]
        .as_array()
        .map(|runs| runs.iter().filter_map(|r| r["text"].as_str()).collect::<String>())
        .or_else(|| value["simpleText"].as_str().map(str::to_string))
        .filter(|t| !t.is_empty())
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtAccount {
    pub name: Option<String>,
    pub handle: Option<String>,
    pub photo_url: Option<String>,
}

pub async fn ytm_account(ytm: &Ytm) -> Result<YtAccount, String> {
    let response = yt_request(&ytm, "account/account_menu", serde_json::json!({})).await?;
    let header = &response["actions"][0]["openPopupAction"]["popup"]["multiPageMenuRenderer"]["header"]
        ["activeAccountHeaderRenderer"];
    let photo_url = header["accountPhoto"]["thumbnails"]
        .as_array()
        .and_then(|thumbs| thumbs.iter().max_by_key(|t| t["width"].as_u64().unwrap_or(0)))
        .and_then(|t| t["url"].as_str())
        .map(str::to_string);
    Ok(YtAccount {
        name: text_of(&header["accountName"]),
        handle: text_of(&header["channelHandle"]),
        photo_url,
    })
}

/// IDs aller gelikten Songs (für das Herz-Symbol)
pub async fn ytm_liked_ids(ytm: &Ytm) -> Result<Vec<String>, String> {
    Ok(ytm_liked_tracks(ytm).await?.into_iter().map(|t| t.id).collect())
}

/// Alle gelikten Songs (für die Erkennung doppelter Songs mit Titel, Künstler und Länge)
pub async fn ytm_liked_tracks(ytm: &Ytm) -> Result<Vec<YtTrack>, String> {
    let query = ytm.rp.query();
    let mut liked = query.music_liked_tracks().await.map_err(err)?;
    liked.tracks.extend_limit(&query, 10_000).await.map_err(err)?;
    Ok(liked.tracks.items.into_iter().map(YtTrack::from).collect())
}

pub async fn ytm_set_like(ytm: &Ytm, id: String, liked: bool) -> Result<(), String> {
    let endpoint = if liked { "like/like" } else { "like/removelike" };
    yt_request(&ytm, endpoint, serde_json::json!({ "target": { "videoId": id } })).await?;
    Ok(())
}

/// Legt eine neue Playlist an (optional gleich mit Songs) und gibt ihre ID zurück.
pub async fn ytm_create_playlist(
    ytm: &Ytm,
    title: String,
    privacy: String,
    video_ids: Vec<String>,
) -> Result<String, String> {
    let privacy = match privacy.as_str() {
        "PUBLIC" | "UNLISTED" => privacy,
        _ => "PRIVATE".to_string(),
    };
    let mut body = serde_json::json!({ "title": title, "description": "", "privacyStatus": privacy });
    if !video_ids.is_empty() {
        body["videoIds"] = serde_json::json!(video_ids);
    }
    let response = yt_request(&ytm, "playlist/create", body).await?;
    response["playlistId"]
        .as_str()
        .map(str::to_string)
        .ok_or_else(|| "YouTube hat keine Playlist angelegt".into())
}

pub async fn ytm_add_to_playlist(
    ytm: &Ytm,
    playlist_id: String,
    video_ids: Vec<String>,
) -> Result<(), String> {
    let actions: Vec<_> = video_ids
        .iter()
        .map(|id| serde_json::json!({ "action": "ACTION_ADD_VIDEO", "addedVideoId": id, "dedupeOption": "DEDUPE_OPTION_SKIP" }))
        .collect();
    let playlist_id = playlist_id.strip_prefix("VL").unwrap_or(&playlist_id).to_string();
    let response = yt_request(
        &ytm,
        "browse/edit_playlist",
        serde_json::json!({ "playlistId": playlist_id, "actions": actions }),
    )
    .await?;
    match response["status"].as_str() {
        Some("STATUS_SUCCEEDED") => Ok(()),
        status => Err(format!("YouTube hat das Hinzufügen abgelehnt ({})", status.unwrap_or("unbekannt"))),
    }
}

/// Eine Änderung nach der anderen, damit die nächste schon die neue Reihenfolge vorfindet
static EDIT_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// Song aus einer eigenen Playlist entfernen. YouTube verlangt dafür die Kennung des Eintrags
/// (nicht nur die des Videos); sie steht nur in der Playlist selbst.
pub async fn ytm_remove_from_playlist(ytm: &Ytm, playlist_id: &str, video_id: &str) -> Result<(), String> {
    let _turn = EDIT_LOCK.lock().await;
    let query = ytm.rp.query().authenticated();
    let entries = playlist_entries(&query, playlist_id, |list| list.iter().any(|e| e.video == video_id)).await?;
    let entry = entries.iter().find(|e| e.video == video_id).ok_or("Der Song wurde in der YouTube-Playlist nicht gefunden")?;
    let action = serde_json::json!({ "action": "ACTION_REMOVE_VIDEO", "setVideoId": entry.id, "removedVideoId": video_id });
    edit_playlist(ytm, playlist_id, action, "das Entfernen").await
}

/// Song einer eigenen Playlist verschieben. `videos`: angezeigte Songs vor der Änderung,
/// `from` → `to`: alte und neue Stelle darin.
pub async fn ytm_move_in_playlist(ytm: &Ytm, playlist_id: &str, videos: &[String], from: usize, to: usize) -> Result<(), String> {
    let _turn = EDIT_LOCK.lock().await;
    let query = ytm.rp.query().authenticated();
    // Ganz ans Ende: dafür muss auch das Ende der Playlist geladen sein
    let last = to + 1 >= videos.len();
    let entries = playlist_entries(&query, playlist_id, |list| !last && move_target(list, videos, from, to).is_some()).await?;
    let (entry, before) = move_target(&entries, videos, from, to).ok_or("Der Song wurde in der YouTube-Playlist nicht gefunden")?;
    let mut action = serde_json::json!({ "action": "ACTION_MOVE_VIDEO_BEFORE", "setVideoId": entry });
    // Ohne Nachfolger kommt der Song ans Ende
    if let Some(before) = before {
        action["movedSetVideoIdSuccessor"] = before.into();
    }
    edit_playlist(ytm, playlist_id, action, "das Verschieben").await
}

async fn edit_playlist(ytm: &Ytm, playlist_id: &str, action: serde_json::Value, what: &str) -> Result<(), String> {
    let playlist_id = playlist_id.strip_prefix("VL").unwrap_or(playlist_id);
    let response = yt_request(ytm, "browse/edit_playlist", serde_json::json!({ "playlistId": playlist_id, "actions": [action] })).await?;
    match response["status"].as_str() {
        Some("STATUS_SUCCEEDED") => Ok(()),
        status => Err(format!("YouTube hat {what} abgelehnt ({})", status.unwrap_or("unbekannt"))),
    }
}

/// Eintrag einer YouTube-Playlist
#[derive(Debug, PartialEq)]
struct Entry {
    video: String,
    /// Kennung des Eintrags (`setVideoId`)
    id: String,
}

/// Kennung des Songs `from` und die des Eintrags, vor den er soll (`None`: ans Ende).
/// Gesucht wird über die Videos statt über die Stelle: Wavely zeigt nicht verfügbare Einträge nicht an.
fn move_target(entries: &[Entry], videos: &[String], from: usize, to: usize) -> Option<(String, Option<String>)> {
    // Steht ein Video mehrmals drin, zählt das wievielte es ist
    let position = |at: usize| {
        let video = videos.get(at)?;
        let nth = videos[..at].iter().filter(|v| *v == video).count();
        entries.iter().enumerate().filter(|(_, e)| e.video == *video).nth(nth).map(|(i, _)| i)
    };
    let moved = &entries[position(from)?].id;
    let next = if to + 1 < videos.len() {
        Some(&entries[position(if to < from { to } else { to + 1 })?])
    } else {
        // Hinter den letzten angezeigten Song, vor nicht angezeigte Einträge
        entries[position(videos.len() - 1)? + 1..].iter().find(|e| e.id != *moved)
    };
    Some((moved.clone(), next.map(|e| e.id.clone())))
}

/// Einträge einer Playlist in ihrer Reihenfolge; blättert weiter, bis `enough` zufrieden ist
async fn playlist_entries(
    query: &rustypipe::client::RustyPipeQuery,
    playlist_id: &str,
    enough: impl Fn(&[Entry]) -> bool,
) -> Result<Vec<Entry>, String> {
    let playlist_id = playlist_id.strip_prefix("VL").unwrap_or(playlist_id);
    let mut body = serde_json::json!({ "browseId": format!("VL{playlist_id}") });
    let mut entries = Vec::new();
    // 100 Songs je Seite
    for _ in 0..=MAX_TRACKS.div_ceil(100) {
        let raw = query.raw(rustypipe::client::ClientType::DesktopMusic, "browse", &body).await.map_err(err)?;
        let json: serde_json::Value = serde_json::from_str(&raw).map_err(err)?;
        // Erste Seite: nur die Songliste, nicht die Vorschläge darunter
        let list = find_key(&json, "musicPlaylistShelfRenderer").unwrap_or(&json);
        collect_entries(list, &mut entries);
        if enough(&entries) {
            break;
        }
        let next = find_key(list, "continuationCommand")
            .and_then(|c| c["token"].as_str())
            .or_else(|| find_key(list, "nextContinuationData").and_then(|c| c["continuation"].as_str()));
        let Some(token) = next else { break };
        body = serde_json::json!({ "continuation": token });
    }
    Ok(entries)
}

/// Erster Wert mit diesem Schlüssel, egal wie tief
fn find_key<'a>(value: &'a serde_json::Value, key: &str) -> Option<&'a serde_json::Value> {
    match value {
        serde_json::Value::Object(map) => map.get(key).or_else(|| map.values().find_map(|v| find_key(v, key))),
        serde_json::Value::Array(list) => list.iter().find_map(|v| find_key(v, key)),
        _ => None,
    }
}

fn collect_entries(value: &serde_json::Value, out: &mut Vec<Entry>) {
    match value {
        serde_json::Value::Object(map) => {
            if let Some(data) = map.get("playlistItemData") {
                if let (Some(video), Some(id)) = (data["videoId"].as_str(), data["playlistSetVideoId"].as_str()) {
                    out.push(Entry { video: video.into(), id: id.into() });
                }
            }
            map.values().for_each(|v| collect_entries(v, out));
        }
        serde_json::Value::Array(list) => list.iter().for_each(|v| collect_entries(v, out)),
        _ => {}
    }
}

#[cfg(test)]
mod playlist_entry_tests {
    use super::*;

    #[test]
    fn signed_out_is_recognized() {
        let reply = |value: &str| {
            serde_json::json!({ "responseContext": { "serviceTrackingParams": [
                { "service": "CSI", "params": [{ "key": "c", "value": "WEB_REMIX" }] },
                { "service": "GFEEDBACK", "params": [{ "key": "logged_in", "value": value }] },
            ] } })
        };
        assert!(signed_out(&reply("0")));
        assert!(!signed_out(&reply("1")));
        assert!(!signed_out(&serde_json::json!({})));
        assert_eq!(crate::problem::classify(LOGIN_EXPIRED), crate::problem::Cause::LoginExpired);
    }

    #[test]
    fn finds_the_entry_not_the_video() {
        let page = serde_json::json!({ "contents": [
            { "row": { "playlistItemData": { "videoId": "a", "playlistSetVideoId": "S1" } } },
            { "row": { "playlistItemData": { "videoId": "b" } } },
            { "row": { "playlistItemData": { "videoId": "b", "playlistSetVideoId": "S2" } } },
            { "row": { "playlistItemData": { "videoId": "b", "playlistSetVideoId": "S3" } } },
            { "more": { "continuationCommand": { "token": "T" } } },
        ] });
        let mut entries = Vec::new();
        collect_entries(&page, &mut entries);
        assert_eq!(entries.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(), ["S1", "S2", "S3"]);
        assert_eq!(find_key(&page, "continuationCommand").unwrap()["token"], "T");
    }

    /// Verschieben wie YouTube nachspielen und mit der angezeigten Liste vergleichen
    #[test]
    fn moves_like_the_shown_list() {
        // „b“ steht zweimal drin, „x“ und „y“ zeigt Wavely nicht an
        let all = ["a", "x", "b", "c", "b", "d", "y"];
        let shown: Vec<String> = all.iter().filter(|v| !["x", "y"].contains(v)).map(|v| v.to_string()).collect();
        let entries: Vec<Entry> = all.iter().enumerate().map(|(i, v)| Entry { video: v.to_string(), id: format!("S{i}") }).collect();
        let shown_ids = ["S0", "S2", "S3", "S4", "S5"];
        for from in 0..shown.len() {
            for to in (0..shown.len()).filter(|t| *t != from) {
                let (moved, before) = move_target(&entries, &shown, from, to).unwrap();
                let mut server: Vec<String> = entries.iter().map(|e| e.id.clone()).filter(|id| *id != moved).collect();
                let at = before.map_or(server.len(), |b| server.iter().position(|id| *id == b).unwrap());
                server.insert(at, moved);
                server.retain(|id| shown_ids.contains(&id.as_str()));
                let mut expected = shown_ids.to_vec();
                let id = expected.remove(from);
                expected.insert(to, id);
                assert_eq!(server, expected, "{from} → {to}");
            }
        }
        // Zu kurz geladen oder nicht (mehr) da
        assert_eq!(move_target(&entries[..3], &shown, 0, 2), None);
        // Letzter Eintrag der Playlist: ohne Nachfolger
        assert_eq!(move_target(&entries[..6], &shown, 0, 4), Some(("S0".into(), None)));
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtHistoryEntry {
    pub track: YtTrack,
    /// Gruppierung von YouTube, z. B. „Heute“, „Gestern“, „Diese Woche“
    pub group: Option<String>,
}

/// Verlauf von YouTube Music (zuletzt gehörte Songs im Konto)
pub async fn ytm_history(ytm: &Ytm) -> Result<Vec<YtHistoryEntry>, String> {
    let query = ytm.rp.query();
    let mut history = query.music_history().await.map_err(err)?;
    history.extend_limit(&query, 200).await.map_err(err)?;
    Ok(history
        .items
        .into_iter()
        .map(|h| YtHistoryEntry {
            group: h.playback_date_txt,
            track: h.item.into(),
        })
        .collect())
}

/// Meldet einen gehörten Song an YouTube, damit er im YouTube-Music-Verlauf erscheint.
/// So macht es auch die YouTube-Music-Webseite: beim Abspielen wird die „videostatsPlaybackUrl“
/// aus der Player-Antwort mit dem Login aufgerufen.
pub async fn ytm_report_play(ytm: &Ytm, id: String) -> Result<(), String> {
    use rand::Rng;
    use sha1::{Digest, Sha1};

    // Zufällige Wiedergabe-ID (cpn), 16 Zeichen – vor dem ersten await erzeugen (Zufallsgenerator ist nicht Send)
    let cpn: String = {
        const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        let mut rng = rand::rng();
        (0..16).map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char).collect()
    };

    let sts = ytm.signature_timestamp().await?;
    let player = yt_request(
        &ytm,
        "player",
        serde_json::json!({
            "videoId": id,
            "playbackContext": { "contentPlaybackContext": { "signatureTimestamp": sts } }
        }),
    )
    .await?;
    let base = player["playbackTracking"]["videostatsPlaybackUrl"]["baseUrl"]
        .as_str()
        .ok_or("YouTube hat keinen Verlaufs-Link geliefert")?;
    let (cookie, session_index) = ytm.rp.user_auth_cookie_header().ok_or("Nicht angemeldet")?;

    // Anmelde-Header wie im Browser: SAPISIDHASH <Zeit>_<SHA1(Zeit SAPISID Origin)>
    const ORIGIN: &str = "https://music.youtube.com";
    let sapisid = cookie
        .split(';')
        .map(str::trim)
        .find_map(|c| c.strip_prefix("SAPISID=").or_else(|| c.strip_prefix("__Secure-3PAPISID=")))
        .ok_or("Login-Cookie unvollständig")?;
    let time = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(err)?
        .as_secs();
    let hash = Sha1::digest(format!("{time} {sapisid} {ORIGIN}").as_bytes());
    let hash: String = hash.iter().map(|b| format!("{b:02x}")).collect();

    let response = ytm
        .http
        .get(format!("{base}&ver=2&c=WEB_REMIX&cpn={cpn}"))
        .header("Cookie", cookie.as_str())
        .header("Authorization", format!("SAPISIDHASH {time}_{hash}"))
        .header("Origin", ORIGIN)
        .header("X-Origin", ORIGIN)
        .header("X-Goog-AuthUser", session_index.as_deref().unwrap_or("0"))
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36",
        )
        .send()
        .await
        .map_err(err)?;
    if response.status().is_success() {
        Ok(())
    } else {
        Err(format!("YouTube antwortete mit {}", response.status()))
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtArtistCard {
    pub id: String,
    pub name: String,
    pub image_url: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtArtist {
    pub id: String,
    pub name: String,
    pub image_url: Option<String>,
    pub description: Option<String>,
    pub subscribers: Option<u64>,
    /// Beliebte Songs
    pub tracks: Vec<YtTrack>,
    pub albums: Vec<YtCollection>,
    pub singles: Vec<YtCollection>,
    pub playlists: Vec<YtCollection>,
    pub similar: Vec<YtArtistCard>,
    /// Playlist mit allen Songs des Künstlers
    pub all_songs_playlist_id: Option<String>,
}

/// Künstlerseite: beliebte Songs, Alben, Singles, Playlists und ähnliche Künstler
pub async fn ytm_artist(ytm: &Ytm, id: String) -> Result<YtArtist, String> {
    let artist = ytm.rp.query().music_artist(&id, false).await.map_err(err)?;
    let (albums, singles): (Vec<_>, Vec<_>) = artist
        .albums
        .into_iter()
        .partition(|a| matches!(a.album_type, rustypipe::model::AlbumType::Album));
    Ok(YtArtist {
        image_url: best_thumbnail(&artist.header_image),
        id: artist.id,
        name: artist.name,
        description: artist.description,
        subscribers: artist.subscriber_count,
        tracks: artist.tracks.into_iter().map(Into::into).collect(),
        albums: albums.into_iter().map(Into::into).collect(),
        singles: singles.into_iter().map(Into::into).collect(),
        playlists: artist.playlists.into_iter().map(Into::into).collect(),
        similar: artist
            .similar_artists
            .into_iter()
            .map(|a| YtArtistCard {
                image_url: best_thumbnail(&a.avatar),
                id: a.id,
                name: a.name,
            })
            .collect(),
        all_songs_playlist_id: artist.tracks_playlist_id,
    })
}

// --- Startseite ---------------------------------------------------------

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtHome {
    /// Meistgehörte Songs in Deutschland
    pub top_tracks: Vec<YtTrack>,
    /// Gerade im Trend
    pub trending: Vec<YtTrack>,
    pub top_artists: Vec<YtArtistCard>,
    pub new_albums: Vec<YtCollection>,
}

/// Charts und Neuerscheinungen für die Startseite (ohne Anmeldung)
pub async fn ytm_home(ytm: &Ytm) -> Result<YtHome, String> {
    let q = ytm.rp.query();
    let (charts, albums) = tokio::join!(q.music_charts(Some(Country::De)), q.music_new_albums());
    let charts = charts.ok();
    let take = |list: Vec<TrackItem>| list.into_iter().take(20).map(Into::into).collect::<Vec<YtTrack>>();
    // YouTube liefert die Chart-Songs inzwischen oft nur als Playlist-Verweis
    async fn tracks_of(ytm: &Ytm, direct: Vec<TrackItem>, playlist: Option<String>) -> Vec<TrackItem> {
        if !direct.is_empty() {
            return direct;
        }
        match playlist {
            Some(id) => ytm.rp.query().music_playlist(&id).await.map(|p| p.tracks.items).unwrap_or_default(),
            None => Vec::new(),
        }
    }
    let (top, trending) = match &charts {
        Some(c) => {
            // Sonst über die Chart-Playlists (Namen sind übersetzt, z. B. „Top 100 der Musikvideos in Deutschland“;
            // die Trend-Liste „Top 20 / Trending 20“ ist eine Album-Playlist mit „OLAK“-ID)
            let top_id = c.playlists.iter().find(|p| p.name.contains("100")).map(|p| p.id.clone());
            let trend_id = c
                .playlists
                .iter()
                .find(|p| p.id.starts_with("OLAK") || p.name.to_lowercase().contains("trend"))
                .map(|p| p.id.clone());
            tokio::join!(
                tracks_of(&ytm, c.top_tracks.clone(), c.top_playlist_id.clone().or(top_id)),
                tracks_of(&ytm, c.trending_tracks.clone(), c.trending_playlist_id.clone().or(trend_id)),
            )
        }
        None => (Vec::new(), Vec::new()),
    };
    Ok(YtHome {
        top_tracks: take(top),
        trending: take(trending),
        top_artists: charts
            .map(|c| {
                c.artists
                    .into_iter()
                    .take(12)
                    .map(|a| YtArtistCard { image_url: best_thumbnail(&a.avatar), id: a.id, name: a.name })
                    .collect()
            })
            .unwrap_or_default(),
        new_albums: albums.map(|a| a.into_iter().take(20).map(Into::into).collect()).unwrap_or_default(),
    })
}

// --- Neuerscheinungen und Stimmungen (Startseite) ------------------------

/// Album oder Single eines Künstlers
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtRelease {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub artwork_url: Option<String>,
    pub year: Option<u16>,
    pub single: bool,
}

/// Alben und Singles eines Künstlers (neueste zuerst, wie YouTube Music sie zeigt)
pub async fn ytm_artist_releases(ytm: &Ytm, id: &str) -> Result<Vec<YtRelease>, String> {
    let artist = ytm.rp.query().music_artist(id, false).await.map_err(err)?;
    let name = artist.name.clone();
    Ok(artist
        .albums
        .into_iter()
        .map(|a| {
            let artist = a.artists.iter().map(|x| x.name.as_str()).collect::<Vec<_>>().join(", ");
            YtRelease {
                artwork_url: best_thumbnail(&a.cover),
                single: !matches!(a.album_type, rustypipe::model::AlbumType::Album),
                artist: if artist.is_empty() { name.clone() } else { artist },
                id: a.id,
                title: a.name,
                year: a.year,
            }
        })
        .collect())
}

/// „JJJJ-MM-TT…“ → Unix-Millisekunden (Mitternacht UTC)
pub fn parse_date_ms(text: &str) -> Option<u64> {
    let mut parts = text.get(..10)?.split('-');
    let y: i64 = parts.next()?.parse().ok()?;
    let m: i64 = parts.next()?.parse().ok()?;
    let d: i64 = parts.next()?.parse().ok()?;
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    // Tage seit 1970 (Algorithmus „days from civil“)
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    (days >= 0).then(|| days as u64 * 86_400_000)
}

/// Erscheinungsdatum eines Albums: YouTube Music verrät nur das Jahr, aber das Video des ersten
/// Songs hat das genaue Datum (bei offiziellen Songs = Erscheinungstag).
pub async fn ytm_release_date(ytm: &Ytm, album_id: &str) -> Option<u64> {
    let album = ytm.rp.query().music_album(album_id).await.ok()?;
    let first = album.tracks.first()?.id.clone();
    let raw = ytm
        .rp
        .query()
        .raw(rustypipe::client::ClientType::Desktop, "player", &serde_json::json!({ "videoId": first }))
        .await
        .ok()?;
    let json: serde_json::Value = serde_json::from_str(&raw).ok()?;
    let micro = &json["microformat"]["playerMicroformatRenderer"];
    let text = micro["publishDate"]
        .as_str()
        .or(micro["uploadDate"].as_str())
        .or(json["microformat"]["microformatDataRenderer"]["uploadDate"].as_str())?;
    parse_date_ms(text)
}

/// Stimmungen und Genres von YouTube Music: (ID, Name, ist Stimmung)
pub async fn ytm_moods(ytm: &Ytm) -> Result<Vec<(String, String, bool)>, String> {
    let genres = ytm.rp.query().music_genres().await.map_err(err)?;
    Ok(genres.into_iter().map(|g| (g.id, g.name, g.is_mood)).collect())
}

/// Songs aus einigen Playlists einer Stimmung (zufällig gewählt)
pub async fn ytm_mood_tracks(ytm: &Ytm, genre_id: &str, playlists: usize) -> Result<Vec<YtTrack>, String> {
    use rand::seq::SliceRandom;
    let genre = ytm.rp.query().music_genre(genre_id).await.map_err(err)?;
    let mut ids: Vec<String> = genre.sections.iter().flat_map(|s| s.playlists.iter().take(6)).map(|p| p.id.clone()).collect();
    ids.dedup();
    ids.shuffle(&mut rand::rng());
    let mut tracks = Vec::new();
    for id in ids.into_iter().take(playlists) {
        if let Ok(p) = ytm.rp.query().music_playlist(&id).await {
            tracks.extend(p.tracks.items.into_iter().map(YtTrack::from));
        }
    }
    if tracks.is_empty() {
        return Err("Keine Songs zu dieser Stimmung gefunden".into());
    }
    Ok(tracks)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dates() {
        assert_eq!(parse_date_ms("1970-01-01"), Some(0));
        assert_eq!(parse_date_ms("2026-12-04T10:00:00-08:00"), Some(1_796_342_400_000));
        assert_eq!(parse_date_ms("2026"), None);
    }

    /// Bricht die Verbindung ab, wird dieselbe Adresse still nochmal versucht (#137)
    #[test]
    fn dropped_connection_is_retried() {
        use std::io::{Read, Write};
        let dir = std::env::temp_dir().join(format!("wavely-test-dropped-{}", std::process::id()));
        std::fs::create_dir_all(dir.join("bin")).unwrap();
        // Platzhalter: yt-dlp darf hier gar nicht gebraucht werden
        std::fs::write(dir.join("bin/yt-dlp.exe"), b"").unwrap();
        let paths = crate::host::Paths { data: dir.clone(), cache: dir.clone() };
        let ytm = Ytm::new(&paths, YtDlp::init(&paths).unwrap()).unwrap();

        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/videoplayback?ip=4040", listener.local_addr().unwrap());
        let server = std::thread::spawn(move || {
            let mut buf = [0u8; 4096];
            // Erste Anfrage: mitten in der Antwort abbrechen
            let (mut c, _) = listener.accept().unwrap();
            let _ = c.read(&mut buf);
            c.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Length: 4\r\nContent-Range: bytes 0-3/4\r\n\r\nab").unwrap();
            drop(c);
            let (mut c, _) = listener.accept().unwrap();
            let _ = c.read(&mut buf);
            c.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Length: 4\r\nContent-Range: bytes 0-3/4\r\n\r\nabcd").unwrap();
        });
        let rt = tokio::runtime::Runtime::new().unwrap();
        let info = StreamInfo { url, size: 4, mime: "audio/webm".into(), headers: vec![], fetched: Instant::now() };
        rt.block_on(async { ytm.streams.lock().await.insert("x".into(), info.clone()) });
        assert_eq!(rt.block_on(ytm.fetch("x", 0, 4)).unwrap(), (b"abcd".to_vec(), 4));
        server.join().unwrap();

        // Server weg: Meldung mit Grund, ohne Adresse, als Verbindungsfehler erkannt
        let Err(PartError::Dropped(e)) = rt.block_on(ytm.fetch_part(&info, 0, 3)) else { panic!("Verbindungsfehler erwartet") };
        println!("{e}");
        assert!(!e.contains("4040") && !e.contains("http://"));
        assert_eq!(crate::problem::classify(&e), crate::problem::Cause::Offline);
        assert_eq!(crate::problem::service_of(&e), "YouTube");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Neuerscheinungen und Stimmungen (Netz nötig): cargo test -- --ignored home_live
    #[test]
    #[ignore]
    fn home_live() {
        let dir = std::env::temp_dir().join("wavely-test-rp");
        std::fs::create_dir_all(&dir).unwrap();
        let rp = RustyPipe::builder().storage_dir(&dir).lang(Language::De).build().unwrap();
        let rt = tokio::runtime::Runtime::new().unwrap();
        let genres = rt.block_on(rp.query().music_genres()).unwrap();
        for g in &genres {
            println!("Genre {} {:?} Stimmung={}", g.id, g.name, g.is_mood);
        }
        // Taylor Swift
        let artist = rt.block_on(rp.query().music_artist("UCPC0L1d253x-KuMNwa05TpA", false)).unwrap();
        for a in artist.albums.iter().take(3) {
            let album = rt.block_on(rp.query().music_album(&a.id)).unwrap();
            let first = album.tracks.first().unwrap().id.clone();
            let raw = rt
                .block_on(rp.query().raw(rustypipe::client::ClientType::Desktop, "player", &serde_json::json!({ "videoId": first })))
                .unwrap();
            let json: serde_json::Value = serde_json::from_str(&raw).unwrap();
            println!("{} ({:?}) → {:?}", a.name, a.year, json["microformat"]["playerMicroformatRenderer"]["publishDate"]);
        }
    }
    fn t(title: &str, artist: &str) -> YtTrack {
        YtTrack { id: String::new(), title: title.into(), artist: Some(artist.into()), artists: vec![], album: None, album_id: None, duration: 0.0, artwork_url: None, url: String::new(), views: None }
    }
    /// Eintrag auch hinter der ersten Seite finden (Netz nötig): cargo test -- --ignored playlist_entry_live
    #[test]
    #[ignore]
    fn playlist_entry_live() {
        let dir = std::env::temp_dir().join("wavely-test-rp");
        std::fs::create_dir_all(&dir).unwrap();
        let rp = RustyPipe::builder().storage_dir(&dir).build().unwrap();
        let rt = tokio::runtime::Runtime::new().unwrap();
        let id = "PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI";
        let query = rp.query();
        let mut list = rt.block_on(query.music_playlist(id)).unwrap();
        rt.block_on(list.tracks.extend_limit(&query, 1000)).unwrap();
        let songs = &list.tracks.items;
        println!("{} Songs", songs.len());
        assert!(songs.len() > 100);
        let entries = rt.block_on(playlist_entries(&query, id, |_| false)).unwrap();
        // Alle angezeigten Songs stehen in derselben Reihenfolge auch in den Einträgen
        let mut rest = entries.iter();
        for song in songs {
            assert!(rest.any(|e| e.video == song.id), "{} fehlt", song.id);
        }
        let first = rt.block_on(playlist_entries(&query, id, |list| list.iter().any(|e| e.video == songs[0].id))).unwrap();
        assert!(first.len() <= 100);
    }

    /// Video-Version zum Song (Netz nötig): cargo test -- --ignored video_version_live
    #[test]
    #[ignore]
    fn video_version_live() {
        let dir = std::env::temp_dir().join("wavely-test-rp");
        std::fs::create_dir_all(&dir).unwrap();
        let rp = RustyPipe::builder().storage_dir(&dir).build().unwrap();
        let rt = tokio::runtime::Runtime::new().unwrap();
        for id in ["x9xQZQn-3ok", "4D7u5KF7SP8"] {
            let details = rt.block_on(rp.query().music_details(id)).unwrap();
            let t = details.track;
            let artists: Vec<String> = t.artists.iter().map(|a| a.name.clone()).collect();
            let query = format!("{} {}", t.name, artists.first().cloned().unwrap_or_default());
            let found = rt.block_on(rp.query().music_search_videos(query.trim())).unwrap();
            let video = pick_video(&found.items.items, id, &t.name, &artists, t.duration.unwrap_or(0) as f64);
            println!("{id} „{}“ von {:?} → Video {video:?}", t.name, artists);
            assert!(video.is_some());
        }
    }

    /// „KI-Songs ausblenden“: Namensregel
    #[test]
    fn ai_names() {
        assert!(ai_name(&t("Marcos KI Songs (Bailando con la Vida)", "Marcos KI Songs")));
        assert!(ai_name(&t("Song", "Made with Suno")));
        assert!(ai_name(&t("Dreams (A.I. Cover)", "x")));
        assert!(!ai_name(&t("Get Lucky", "Daft Punk")));
        assert!(!ai_name(&t("Planetarium", "Ai Otsuka")));
        assert!(!ai_name(&t("Kiss", "Prince")));
        assert!(!ai_name(&t("Bad Times Deep House", "imael")));
    }
}
