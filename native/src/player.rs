//! Warteschlange und Wiedergabesteuerung (entspricht player.svelte.js).

use std::sync::{
    atomic::{AtomicU64, Ordering},
    Arc,
};

use serde::{Deserialize, Serialize};

use crate::{
    audio::{
        source::{FetchChunk, HttpSource},
        Command, Generation,
    },
    services::ytm::Ytm,
};

/// Song aus einer beliebigen Quelle (gleiches JSON-Format wie in der bisherigen Wavely)
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Track {
    /// "youtube" | "local" | "soundcloud" | "spotify"
    pub source: String,
    #[serde(deserialize_with = "string_or_number")]
    pub id: String,
    pub title: String,
    pub artist: Option<String>,
    /// Einzelne Künstler mit Kanal-ID (anklickbar)
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub artists: Vec<ArtistRef>,
    pub album: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub album_id: Option<String>,
    pub duration: f64,
    pub artwork_url: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    /// Lokale Datei
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    /// SoundCloud: nur 30-Sekunden-Ausschnitt
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub snipped: bool,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct ArtistRef {
    pub id: Option<String>,
    pub name: String,
}

/// SoundCloud-IDs sind in alten Daten Zahlen
fn string_or_number<'de, D: serde::Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    Ok(match serde_json::Value::deserialize(d)? {
        serde_json::Value::String(s) => s,
        serde_json::Value::Number(n) => n.to_string(),
        _ => String::new(),
    })
}

impl From<crate::services::ytm::YtTrack> for Track {
    fn from(t: crate::services::ytm::YtTrack) -> Self {
        Self {
            source: "youtube".into(),
            id: t.id,
            title: t.title,
            artist: t.artist,
            artists: t.artists.into_iter().map(|a| ArtistRef { id: a.id, name: a.name }).collect(),
            album: t.album,
            album_id: t.album_id,
            duration: t.duration,
            artwork_url: t.artwork_url,
            url: Some(t.url),
            ..Default::default()
        }
    }
}

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Repeat {
    #[default]
    Off,
    All,
    One,
}

/// Neuer Song in einer Playlist
#[derive(Clone, Debug)]
pub struct PlaylistAdd {
    pub track: Track,
    /// Song davor
    pub prev: Option<Track>,
    /// Ganz hinten angehängt
    pub last: bool,
}

#[derive(Default)]
pub struct State {
    pub queue: Vec<Track>,
    pub index: Option<usize>,
    pub playing: bool,
    pub loading: bool,
    pub position: f64,
    pub duration: f64,
    pub volume: f32,
    pub muted: bool,
    pub shuffle: bool,
    pub repeat: Repeat,
    pub error: Option<String>,
    /// Beim Fehler: Knopf „Erneut versuchen“ zeigen
    pub error_retry: bool,
    /// Ereignisse der Audio-Engine gehören zu diesem Ladevorgang
    pub generation: Generation,
    /// Ursprüngliche Reihenfolge (für das Aufheben der Zufallswiedergabe)
    pub original: Vec<Track>,
    /// Fehler hintereinander
    pub error_streak: u32,
    /// Ab hier stehen Autoplay-Vorschläge in der Warteschlange
    pub auto_from: Option<usize>,
}

impl State {
    pub fn current(&self) -> Option<&Track> {
        self.index.and_then(|i| self.queue.get(i))
    }

    /// Nächster und übernächster Song beim Weiterschalten
    pub fn upcoming(&self) -> (Option<Track>, Option<Track>) {
        let Some(i) = self.index else { return (None, None) };
        let at = |n: usize| match self.queue.get(i + n) {
            Some(t) => Some(t.clone()),
            None if self.repeat == Repeat::All && self.queue.len() > n => self.queue.get((i + n) % self.queue.len()).cloned(),
            None => None,
        };
        (at(1), at(2))
    }

    /// In die Playlist, aus der gerade gespielt wird, kam ein Song dazu: auch hier einreihen, hinter
    /// `prev` bzw. (`last`) ans Ende vor die Autoplay-Vorschläge. Bei Zufall an eine Stelle, die noch
    /// kommt (`pick(n)` wählt aus 0..n). `false`, wenn er schon drin ist.
    pub fn follow(&mut self, new: &PlaylistAdd, pick: impl FnOnce(usize) -> usize) -> bool {
        let Some(i) = self.index.filter(|i| *i < self.queue.len()) else { return false };
        let same = |a: &Track, b: &Track| a.source == b.source && a.id == b.id;
        let own = self.auto_from.unwrap_or(self.queue.len()).min(self.queue.len());
        if same(&self.queue[i], &new.track) || self.original.iter().chain(&self.queue[..own]).any(|t| same(t, &new.track)) {
            return false;
        }
        // Kommt er sowieso noch als Vorschlag: nicht doppelt
        let after = own.max(i + 1);
        if let Some(at) = self.queue[after..].iter().position(|t| same(t, &new.track)) {
            self.queue.remove(after + at);
        }
        let prev = new.prev.as_ref().filter(|_| !new.last);
        let behind = |list: &[Track]| prev.and_then(|p| list.iter().position(|t| same(t, p))).map(|p| p + 1);
        let at = if self.shuffle { i + 1 + pick(after - i) } else { behind(&self.queue[..own]).unwrap_or(after) };
        let base = behind(&self.original).unwrap_or(self.original.len());
        self.queue.insert(at, new.track.clone());
        self.original.insert(base, new.track.clone());
        if at <= i {
            self.index = Some(i + 1);
        }
        if let Some(a) = self.auto_from.as_mut().filter(|a| at <= **a) {
            *a += 1;
        }
        true
    }

    /// Song ging nicht: Soll der nächste in der Warteschlange kommen? Nach drei Fehlern
    /// hintereinander wird angehalten, statt die ganze Warteschlange durchzuprobieren.
    pub fn skip_after_error(&mut self, may_skip: bool) -> bool {
        self.error_streak += 1;
        if self.error_streak >= 3 {
            self.error = Some("Mehrere Songs gingen nicht – angehalten".into());
            self.error_retry = true;
            self.error_streak = 0;
            return false;
        }
        may_skip && self.index.is_some_and(|i| i + 1 < self.queue.len())
    }
}

/// Die Kubik-Kurve macht den Regler im leisen Bereich feiner (wie bisher)
pub fn gain(volume: f32, muted: bool) -> f32 {
    if muted {
        0.0
    } else {
        volume.powi(3)
    }
}

static LOAD_SEQ: AtomicU64 = AtomicU64::new(0);
const SUPERSEDED: &str = "durch neueren Song ersetzt";

/// Startet das Laden eines Songs im Hintergrund. Liefert die Generation über `engine.load`.
/// Quelle: eigene Datei (lokal oder offline gespeichert), SoundCloud direkt, sonst YouTube-Stream
/// (Spotify- und SoundCloud-Songs über den passenden YouTube-Song).
pub fn start_load(
    app: &Arc<crate::App>,
    track: Track,
    start_at: f64,
    on_generation: impl FnOnce(Result<Generation, String>) + Send + 'static,
) {
    let engine = app.engine.clone();
    let ytm: Arc<Ytm> = app.ytm.clone();
    // Inzwischen ein anderer Song angefordert (z. B. Story beendet, schnell weitergeschaltet)?
    // Dann diesen nicht mehr starten – sonst liefe er nach dem neueren los.
    let seq = LOAD_SEQ.fetch_add(1, Ordering::SeqCst) + 1;
    let current = move || LOAD_SEQ.load(Ordering::SeqCst) == seq;
    engine.send(Command::Stop);
    let handle = app.rt.clone();
    let lufs = app.loudness.lock().unwrap().get(&format!("{}:{}", track.source, track.id)).copied();
    let app = app.clone();
    handle.clone().spawn(async move {
        let result = async {
            let file_path = track
                .path
                .clone()
                .filter(|p| std::path::Path::new(p).exists())
                .or_else(|| app.offline.path_of(&track.id));
            if let Some(path) = &file_path {
                let file = std::fs::File::open(path).map_err(|e| format!("Datei nicht lesbar: {e}"))?;
                if !current() {
                    return Err(SUPERSEDED.into());
                }
                let ext = std::path::Path::new(path).extension().and_then(|e| e.to_str()).map(str::to_lowercase);
                return Ok(engine.load(Box::new(file), ext, start_at, lufs));
            }
            if let Some(source) = app.soundcloud_source(&track).await {
                if !current() {
                    return Err(SUPERSEDED.into());
                }
                return Ok(engine.load(source.0, Some(source.1), start_at, lufs));
            }
            if !current() {
                return Err(SUPERSEDED.into());
            }
            // Schon vorab geladen (Ende des vorigen Songs, siehe preload_next)?
            if start_at < 1.0 {
                let key = format!("{}:{}", track.source, track.id);
                let ready = app.preloaded.lock().unwrap().take_if(|p| p.key == key);
                if let Some(p) = ready {
                    return Ok(engine.load(Box::new(p.source), p.hint, start_at, lufs));
                }
            }
            let id = app.resolve_video(&track).await?;
            let hint = ytm.stream_hint(&id).await.map(str::to_string);
            let fetch_ytm = ytm.clone();
            let fetch: FetchChunk = Arc::new(move |start, len| {
                let ytm = fetch_ytm.clone();
                let id = id.clone();
                handle.block_on(async move { ytm.fetch(&id, start, len).await })
            });
            // Das erste Stück blockierend holen – nicht im Tokio-Thread
            let source = tokio::task::spawn_blocking(move || HttpSource::open(fetch)).await.map_err(|e| e.to_string())??;
            if !current() {
                return Err(SUPERSEDED.into());
            }
            Ok(engine.load(Box::new(source), hint, start_at, lufs))
        }
        .await;
        if matches!(&result, Err(e) if e == SUPERSEDED) {
            return;
        }
        on_generation(result);
    });
}

/// Vorab geladener Anfang des nächsten Songs (YouTube-Stream mit erstem Stück)
pub struct Preloaded {
    /// "quelle:id"
    pub key: String,
    pub source: HttpSource,
    pub hint: Option<String>,
}

/// Nächste Songs vorbereiten, damit sie ohne „Lädt…“ starten – auch beim Weiterschalten: vom
/// nächsten die Stream-Adresse (yt-dlp braucht ein paar Sekunden) und das erste Stück, vom
/// übernächsten nur die Adresse. `late`: kurz vor Schluss noch einmal, falls es vorher nicht
/// geklappt hat.
pub fn preload_next(app: &Arc<crate::App>, late: bool) {
    let (next, after) = {
        let s = app.state.lock().unwrap();
        if s.repeat == Repeat::One && late {
            return;
        }
        s.upcoming()
    };
    let Some(track) = next else { return };
    let key = format!("{}:{}", track.source, track.id);
    // Nur einmal je Song (und Zeitpunkt) anstoßen
    {
        let started_key = format!("{key}|{late}");
        let mut started = app.preload_key.lock().unwrap();
        if started.as_deref() == Some(started_key.as_str()) {
            return;
        }
        *started = Some(started_key);
    }
    let app = app.clone();
    app.rt.clone().spawn(async move {
        let ready = app.preloaded.lock().unwrap().as_ref().is_some_and(|p| p.key == key);
        if !ready {
            preload(&app, &track, key).await;
        }
        if let Some(track) = after.filter(|t| !late && !starts_at_once(&app, t) && !plays_from_soundcloud(t)) {
            if let Ok(id) = app.resolve_video(&track).await {
                app.ytm.prefetch(&id).await;
            }
        }
    });
}

/// Lokal und offline startet sofort; Spotify Premium spielt Spotify selbst
fn starts_at_once(app: &Arc<crate::App>, track: &Track) -> bool {
    if track.path.as_ref().is_some_and(|p| std::path::Path::new(p).exists()) || app.offline.path_of(&track.id).is_some() {
        return true;
    }
    #[cfg(windows)]
    if app.can_play_on_spotify(track) {
        return true;
    }
    false
}

fn plays_from_soundcloud(track: &Track) -> bool {
    track.source == "soundcloud" && !track.snipped
}

async fn preload(app: &Arc<crate::App>, track: &Track, key: String) {
    if starts_at_once(app, track) {
        return;
    }
    if plays_from_soundcloud(track) {
        // Lädt die Datei in den Zwischenspeicher, start_load findet sie dann sofort
        let _ = app.soundcloud.prepared_file(&track.id).await;
        return;
    }
    let Ok(id) = app.resolve_video(track).await else { return };
    let ytm = app.ytm.clone();
    let hint = ytm.stream_hint(&id).await.map(str::to_string);
    let handle = app.rt.clone();
    let fetch: FetchChunk = Arc::new(move |start, len| {
        let ytm = ytm.clone();
        let id = id.clone();
        handle.block_on(async move { ytm.fetch(&id, start, len).await })
    });
    let Ok(Ok(source)) = tokio::task::spawn_blocking(move || HttpSource::open(fetch)).await else { return };
    // Inzwischen weitergesprungen oder Warteschlange geändert? Dann nicht den Platz des richtigen nehmen
    let wanted = app.state.lock().unwrap().upcoming().0.is_some_and(|t| format!("{}:{}", t.source, t.id) == key);
    if wanted {
        *app.preloaded.lock().unwrap() = Some(Preloaded { key, source, hint });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn upcoming_songs() {
        let t = |id: &str| Track { id: id.into(), ..Default::default() };
        let ids = |s: &State| {
            let (a, b) = s.upcoming();
            (a.map(|t| t.id), b.map(|t| t.id))
        };
        let mut s = State { queue: vec![t("a"), t("b"), t("c")], index: Some(0), ..Default::default() };
        assert_eq!(ids(&s), (Some("b".into()), Some("c".into())));
        s.index = Some(2);
        assert_eq!(ids(&s), (None, None));
        s.repeat = Repeat::All;
        assert_eq!(ids(&s), (Some("a".into()), Some("b".into())));
        s.index = None;
        assert_eq!(ids(&s), (None, None));
    }

    #[test]
    fn follows_the_playlist() {
        let t = |id: char| Track { id: id.into(), ..Default::default() };
        let list = |ids: &str| ids.chars().map(t).collect::<Vec<_>>();
        let text = |l: &[Track]| l.iter().map(|t| t.id.as_str()).collect::<String>();
        let add = |id: char, prev: char, last: bool| PlaylistAdd { track: t(id), prev: Some(t(prev)), last };
        let state = |queue: &str, index: usize, auto: Option<usize>| State { queue: list(queue), original: list(&queue[..auto.unwrap_or(queue.len())]), index: Some(index), auto_from: auto, ..Default::default() };
        // Hinten angehängt: vor die Vorschläge
        let mut s = state("abcXY", 0, Some(3));
        assert!(s.follow(&add('n', 'c', true), |_| 0));
        assert_eq!((text(&s.queue), text(&s.original), s.index, s.auto_from), ("abcnXY".into(), "abcn".into(), Some(0), Some(4)));
        assert!(!s.follow(&add('n', 'c', true), |_| 0), "nicht doppelt");
        // Laufen schon Vorschläge: gleich als Nächstes, und nicht noch einmal als Vorschlag
        let mut s = state("abXYZ", 2, Some(2));
        assert!(s.follow(&add('Z', 'b', true), |_| 0));
        assert_eq!((text(&s.queue), s.current().unwrap().id.clone()), ("abXZY".into(), "X".into()));
        // Den laufenden Vorschlag selbst in die Playlist getan
        assert!(!s.follow(&add('X', 'b', true), |_| 0));
        // Mitten hinein, vor den laufenden Song
        let mut s = state("abc", 2, None);
        assert!(s.follow(&add('n', 'a', false), |_| 0));
        assert_eq!((text(&s.queue), s.current().unwrap().id.clone()), ("anbc".into(), "c".into()));
        // Zufall: irgendwo nach dem laufenden Song, ohne Zufall wieder an der richtigen Stelle
        for (k, want) in ["canb", "cabn"].iter().enumerate() {
            let mut s = state("cab", 1, None);
            (s.original, s.shuffle) = (list("abc"), true);
            assert!(s.follow(&add('n', 'a', false), |n| { assert_eq!(n, 2); k }));
            assert_eq!((text(&s.queue), text(&s.original)), (want.to_string(), "anbc".into()));
        }
        assert!(!State::default().follow(&add('n', 'a', true), |_| 0));
    }

    #[test]
    fn skips_after_error() {
        let mut s = State { queue: vec![Track::default(); 5], index: Some(0), ..Default::default() };
        assert!(s.skip_after_error(true));
        s.index = Some(1);
        assert!(s.skip_after_error(true));
        s.index = Some(2);
        // Dritter Fehler hintereinander: anhalten
        assert!(!s.skip_after_error(true));
        assert!(s.error.is_some() && s.error_retry && s.error_streak == 0);
        // Mitglied im Raum oder Story: nicht selbst weiterspringen
        assert!(!s.skip_after_error(false));
        // Letzter Song: stehen bleiben, die Ursache bleibt sichtbar
        s = State { queue: vec![Track::default()], index: Some(0), ..Default::default() };
        assert!(!s.skip_after_error(true));
        assert!(s.error.is_none());
    }
}
