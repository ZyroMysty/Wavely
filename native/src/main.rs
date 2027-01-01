// Kein Konsolenfenster in der fertigen App
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod account;
mod admin_errors;
mod challenges;
mod audio;
mod auto_playlists;
mod covers;
mod dedupe;
mod devices;
mod dragdrop;
mod errorlog;
mod home;
mod friends;
mod host;
mod icon;
mod keys;
mod local;
#[cfg(windows)]
mod logins;
mod menu;
#[cfg(windows)]
mod mini_ui;
mod nav;
mod now_playing;
mod playlist_menu;
mod playlists;
mod points;
mod recap;
mod resolve;
mod updater;
mod offline;
mod pages;
mod panel;
mod player;
mod problem;
mod services;
mod settings;
mod shared;
mod shuffle;
mod sort;
mod soundcloud_view;
mod spam;
#[cfg(windows)]
mod spotify_engine;
mod spotify_view;
mod store;
mod story;
mod story_stats;
mod rtdb;
mod together;
#[cfg(windows)]
mod tray_ui;
mod instance;
mod wavely;
mod youtube;
#[cfg(windows)]
mod win;

use std::{
    rc::Rc,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex,
    },
};

use slint::{ComponentHandle, ModelRc, VecModel, Weak};

use audio::{Command, Engine, Event};
use player::{Repeat, State, Track};
use services::{ytdlp::YtDlp, ytm::Ytm};

slint::include_modules!();

/// Alles, was die Oberfläche und die Hintergrund-Aufgaben gemeinsam brauchen
pub struct App {
    pub ui: Weak<AppWindow>,
    pub rt: tokio::runtime::Handle,
    pub engine: Arc<Engine>,
    pub ytm: Arc<Ytm>,
    pub state: Mutex<State>,
    pub covers: covers::Covers,
    /// Gewählte Ansicht der Seitenleiste
    pub view: Mutex<String>,
    /// Seitenverlauf je Ansicht (letzte = aktuelle Seite)
    pub stacks: Mutex<std::collections::HashMap<String, Vec<nav::PageKind>>>,
    /// Gerade angezeigte Seite (für Klicks)
    pub page: Mutex<pages::PageData>,
    /// Zählt Seitenwechsel: verspätete Ergebnisse alter Seiten werden verworfen
    pub page_token: AtomicU64,
    pub yt_logged_in: AtomicBool,
    /// YouTube-Anmeldung wird gerade geprüft (Bibliothek zeigt so lange einen Hinweis)
    pub yt_checking: AtomicBool,
    /// Wann die YouTube-Anmeldung zuletzt erneuert wurde (immer nur eine Erneuerung zugleich)
    pub yt_renewed: tokio::sync::Mutex<Option<std::time::Instant>>,
    /// Gelikte YouTube-Songs (Video-IDs)
    pub liked: Mutex<std::collections::HashSet<String>>,
    /// Gelikte YouTube-Songs zum Erkennen von Doppelten (Video-ID, Vergleichsform)
    pub liked_songs: Mutex<Vec<(String, dedupe::SongKey)>>,
    /// Eigene YouTube-Playlists (ID, Name), zu denen man Songs hinzufügen kann
    pub yt_playlists: Mutex<Vec<(String, String)>>,
    /// Eigene Spotify-Playlists (ID, Name), zu denen man Songs hinzufügen kann
    pub sp_playlists: Mutex<Vec<(String, String)>>,
    /// Wann beide Listen zuletzt geladen wurden (playlist_menu)
    pub remote_playlists_at: Mutex<Option<std::time::Instant>>,
    pub playlists: Mutex<playlists::Playlists>,
    /// Charts für die Startseite
    pub charts: Mutex<Option<services::ytm::YtHome>>,
    pub charts_loading: AtomicBool,
    pub menu: Mutex<Option<menu::MenuContext>>,
    pub toast_token: AtomicU64,
    /// Knopf „Erneut versuchen“ der angezeigten Meldung
    pub toast_retry: Mutex<Option<Arc<dyn Fn() + Send + Sync>>>,
    /// Admins: Übersicht der Fehlerberichte (Filter, geladene Berichte)
    pub error_reports: Mutex<admin_errors::ReportsView>,
    /// Namensdialog: umzubenennende Playlist (None = neue) und Songs für eine neue Playlist
    pub dialog_target: Mutex<Option<String>>,
    pub dialog_tracks: Mutex<Vec<Track>>,
    pub store: store::Store,
    pub paths: host::Paths,
    pub local_tracks: Mutex<Vec<Track>>,
    pub offline: offline::Offline,
    pub soundcloud: Arc<services::soundcloud::SoundCloud>,
    pub spotify: Arc<services::spotify::Spotify>,
    #[cfg(windows)]
    pub spotify_playback: Mutex<spotify_engine::SpotifyPlayback>,
    pub lastfm: Arc<services::lastfm::LastFm>,
    /// Schlaf-Timer: Ende, „am Ende des Songs“, Zähler (ältere Timer verfallen)
    pub sleep_until: Mutex<Option<std::time::Instant>>,
    /// Zeitraum im Rückblick
    pub recap_range: Mutex<String>,
    /// Gewählter Reiter der Einstellungen
    pub settings_tab: Mutex<String>,
    /// Scrollposition je Seite (siehe nav.rs)
    pub scroll: Mutex<nav::ScrollMemory>,
    /// Stelle des Drei-Punkte-Menüs (Untermenüs öffnen dort)
    pub more_menu_at: Mutex<(f32, f32)>,
    /// Zuletzt geladener Stand von Netz-Seiten (YouTube, SoundCloud, Spotify) mit Fingerabdruck
    pub page_cache: Mutex<std::collections::HashMap<String, (pages::PageData, String)>>,
    /// Gefundenes Update
    pub update: Mutex<Option<updater::Manifest>>,
    /// Admins: Versionen für „Version auswählen“
    pub versions: Mutex<Vec<updater::Choice>>,
    /// Zusammen hören
    pub room: Mutex<Option<together::Room>>,
    pub room_generation: AtomicU64,
    /// Beim Mithören bestimmt der Gastgeber, was als Nächstes kommt
    pub autoplay_blocked: AtomicBool,
    /// Song, dessen Cover der Mini-Player gerade hat
    pub mini_cover_key: Mutex<Option<String>>,
    /// Vorab geladener nächster Song (player::preload_next) und für welchen Song es angestoßen wurde
    pub preloaded: Mutex<Option<player::Preloaded>>,
    pub preload_key: Mutex<Option<String>>,
    /// Cover, das die Wiedergabeleiste gerade zeigt bzw. lädt
    pub player_cover: Mutex<Option<String>>,
    /// Cover der großen Ansicht (now_playing.rs)
    pub big_cover: Mutex<Option<String>>,
    pub sleep_end_of_track: AtomicBool,
    pub sleep_token: AtomicU64,
    /// Gemessene Lautheit je Song (für die Angleichung)
    pub loudness: Mutex<std::collections::HashMap<String, f32>>,
    /// Zuordnungen Spotify/SoundCloud → YouTube
    pub matches: resolve::Matches,
    /// Discord-Status (Verbindung zum Discord-Client)
    pub presence: Arc<Mutex<services::presence::Presence>>,
    /// Offenes Seitenfeld rechts und dessen Songs/Zeilen
    pub panel: Mutex<String>,
    pub panel_tracks: Mutex<Vec<Track>>,
    pub panel_rows: Mutex<Vec<Option<usize>>>,
    /// Liedtext: Song-Schlüssel, Ergebnis, Zeilen mit Zeit, lädt gerade
    pub lyrics: Mutex<(String, Option<services::lyrics::Lyrics>, Vec<(f64, String)>, bool)>,
    pub local_loading: Mutex<bool>,
    pub local_watcher: services::library::Watcher,
    pub account: account::Account,
    /// Freunde (Liste, Nachrichten, Aktivität)
    pub friends: friends::Friends,
    /// Gemeinsame Playlists (Abgleich mit sharedPlaylists/)
    pub shared: shared::SharedState,
    /// Zählt Anmeldungen: ein alter Abgleich hört auf, wenn sich jemand neu anmeldet
    pub sync_generation: AtomicU64,
    pub sync_status: Mutex<String>,
    pub account_busy: Mutex<bool>,
    pub account_error: Mutex<Option<String>>,
    /// Neue Hör-Einträge, die noch ins Konto müssen
    pub plays_to_upload: Mutex<Vec<serde_json::Value>>,
    pub settings: Mutex<store::Settings>,
    pub history: Mutex<Vec<store::HistoryEntry>>,
    /// Laufender Song für die Hörstatistik
    pub listening: Mutex<Option<Listening>>,
    /// Zeitpunkt der letzten Sicherung der Warteschlange
    pub last_resume_save: Mutex<std::time::Instant>,
    /// Rückblick als Story (story.rs)
    pub story: story::StoryState,
    /// Startseite: Weiterhören, Tagesmixe, Neuerscheinungen (siehe home.rs)
    pub home: home::HomeState,
    /// Punkte für neu entdeckte Songs (siehe points.rs)
    pub points: points::Points,
    pub devices: devices::Devices,
    /// Automatische Playlists (siehe auto_playlists.rs)
    pub auto: auto_playlists::AutoState,
}

/// Gerade gehörter Song: nur zusammenhängend gehörte Zeit zählt (wie stats.svelte.js)
pub struct Listening {
    pub track: Track,
    pub started_at: u64,
    pub listened: f64,
    pub last_pos: f64,
    /// Schon an Last.fm gemeldet
    pub scrobbled: bool,
    /// Schon auf Punkte geprüft (points.rs)
    pub pointed: bool,
}

/// Mindestens so lange gehört, damit ein Song in die Statistik kommt
const MIN_LISTENED: f64 = 10.0;

pub fn format_time(seconds: f64) -> String {
    if !seconds.is_finite() || seconds < 0.0 {
        return "0:00".into();
    }
    let s = seconds as u64;
    format!("{}:{:02}", s / 60, s % 60)
}

/// Position und Zeit in der Wiedergabeleiste anzeigen (nie hinter dem Songende)
pub fn show_position(ui: &AppWindow, position: f64, duration: f64) {
    let position = if duration > 0.0 { position.clamp(0.0, duration) } else { position.max(0.0) };
    let p = ui.global::<Player>();
    p.set_position(position as f32);
    p.set_position_text(format_time(position).into());
}

impl App {
    /// Ganzes Fenster neu zeichnen und komplett an Windows übergeben (im UI-Thread aufrufen).
    ///
    /// Slint zeichnet mit dem Software-Renderer nur geänderte Bereiche. Minimiert behält Slint
    /// aber die alte Fenstergröße und zeichnet weiter (z. B. den Fortschrittsbalken); diese Bilder
    /// verwirft Windows, Slint hält sie trotzdem für angezeigt. Nach dem Wiederherstellen kämen
    /// dann nur noch die kleinen Änderungen an – der Rest bliebe durchsichtig oder alt.
    pub fn force_full_repaint(&self) {
        if let Some(ui) = self.ui.upgrade() {
            ui.set_repaint_flip(!ui.get_repaint_flip());
            ui.window().request_redraw();
        }
    }

    /// Änderung im UI-Thread ausführen
    fn ui(self: &Arc<Self>, f: impl FnOnce(&AppWindow) + Send + 'static) {
        let weak = self.ui.clone();
        let _ = slint::invoke_from_event_loop(move || {
            if let Some(ui) = weak.upgrade() {
                f(&ui);
            }
        });
    }

    /// Player-Leiste und Warteschlange aus dem Zustand aktualisieren
    fn sync_player(self: &Arc<Self>) {
        // Zustand erst im UI-Thread lesen: sync_player läuft auch aus anderen Threads (Audio,
        // Netz). Würde der Zustand vorher gelesen, könnte ein früher gelesener, älterer Stand
        // nach einem neueren ankommen – dann zeigte die Leiste noch den vorigen Song.
        let app = self.clone();
        self.ui(move |ui| app.sync_player_now(ui));
    }

    /// Teil von sync_player im UI-Thread
    fn sync_player_now(self: &Arc<Self>, ui: &AppWindow) {
        let (title, artist, has_track, playing, loading, error, duration, volume, muted, shuffle, repeat, index, art, position) = {
            let s = self.state.lock().unwrap();
            let t = s.current();
            (
                t.map(|t| t.title.clone()).unwrap_or_default(),
                t.and_then(|t| t.artist.clone()).unwrap_or_default(),
                t.is_some(),
                s.playing,
                s.loading,
                s.error.clone().unwrap_or_default(),
                s.duration,
                s.volume,
                s.muted,
                s.shuffle,
                s.repeat,
                s.index.map(|i| i as i32).unwrap_or(-1),
                t.and_then(covers::cover_url),
                s.position,
            )
        };
        let (can_like, liked) = {
            let s = self.state.lock().unwrap();
            match s.current() {
                Some(t) if t.source == "youtube" && self.yt_logged_in.load(Ordering::Relaxed) => {
                    (true, self.liked.lock().unwrap().contains(&t.id))
                }
                _ => (false, false),
            }
        };
        let can_open_video = self.state.lock().unwrap().current().is_some_and(|t| t.source == "youtube");
        let app = self.clone();
        let art_url = art.clone();
        {
            let p = ui.global::<Player>();
            p.set_title(title.into());
            p.set_artist(artist.into());
            p.set_has_track(has_track);
            p.set_playing(playing);
            p.set_loading(loading);
            p.set_can_retry(!error.is_empty() && self.state.lock().unwrap().error_retry);
            p.set_error(error.into());
            p.set_duration(duration as f32);
            p.set_duration_text(format_time(duration).into());
            show_position(ui, position, duration);
            p.set_volume(volume);
            p.set_muted(muted);
            p.set_shuffle(shuffle);
            p.set_repeat(match repeat {
                Repeat::Off => "off",
                Repeat::All => "all",
                Repeat::One => "one",
            }
            .into());
            p.set_queue_index(index);
            // Windows: Medientasten-Overlay und Taskleisten-Buttons
            #[cfg(windows)]
            {
                let local_cover = win::media::update(win::media::MediaInfo {
                    has_track,
                    playing,
                    title: has_track.then(|| p.get_title().to_string()),
                    artist: has_track.then(|| p.get_artist().to_string()),
                    album: None,
                    artwork_url: art_url.clone().filter(|u| !u.is_empty()),
                });
                // Lokale Cover kann Windows nicht selbst laden: Bild verkleinert nachreichen
                // (Sperrbildschirm, Medienkachel)
                if let Some(url) = local_cover {
                    app.load_media_cover(url);
                }
                win::tray::update(has_track, playing, &p.get_title(), &p.get_artist());
                win::taskbar::update(win::taskbar::TaskbarState { has_track, playing, liked: can_like.then_some(liked) });
                app.sync_mini();
            }
            p.set_can_like(can_like);
            p.set_liked(liked);
            p.set_can_open_video(can_open_video);
            match art {
                Some(url) if !url.is_empty() => {
                    // Gleiches Cover wie schon angezeigt: nicht erst ausblenden (kein Flackern)
                    let same = *app.player_cover.lock().unwrap() == Some(url.clone());
                    if !same {
                        p.set_has_cover(false);
                        *app.player_cover.lock().unwrap() = Some(url.clone());
                        let weak = app.ui.clone();
                        let a = app.clone();
                        app.covers.load(&app, url.clone(), 112, move |image| {
                            // Kommt das Bild eines vorigen Songs erst nach dem nächsten an, nicht anzeigen
                            if *a.player_cover.lock().unwrap() != Some(url) {
                                return;
                            }
                            if let Some(ui) = weak.upgrade() {
                                ui.global::<Player>().set_cover(image);
                                ui.global::<Player>().set_has_cover(true);
                                ui.set_repaint_flip(!ui.get_repaint_flip());
                            }
                        });
                    }
                }
                _ => {
                    *app.player_cover.lock().unwrap() = None;
                    p.set_has_cover(false);
                }
            }
            app.sync_now_playing(ui);
            // Liedanzeige links in der Wiedergabeleiste: Slint zeichnet nur Bereiche neu, die es für
            // geändert hält, und übersieht diesen Teil manchmal (Titel, Cover und Herz blieben alt,
            // bis zufällig etwas anderes dort neu gezeichnet wurde). sync_player läuft nur bei echten
            // Änderungen (nicht beim Fortschritt), also hier das ganze Fenster neu zeichnen.
            app.force_full_repaint();
        }
    }

    /// Song in der Warteschlange anspielen
    pub fn queue_jump(self: &Arc<Self>, index: usize) {
        if self.together_intercept(together::Ctl::Jump(index)) {
            return;
        }
        self.load(index, 0.0);
    }

    /// Warteschlange umsortieren (Ziehen); der laufende Song spielt weiter
    pub fn queue_move(self: &Arc<Self>, from: usize, to: usize) {
        if self.together_intercept(together::Ctl::Move(from, to)) {
            return;
        }
        self.queue_move_now(from, to);
    }

    fn queue_move_now(self: &Arc<Self>, from: usize, to: usize) {
        {
            let mut s = self.state.lock().unwrap();
            if from >= s.queue.len() || to >= s.queue.len() || from == to {
                return;
            }
            let track = s.queue.remove(from);
            s.queue.insert(to, track);
            s.index = s.index.map(|cur| {
                if cur == from {
                    to
                } else if from < cur && to >= cur {
                    cur - 1
                } else if from > cur && to <= cur {
                    cur + 1
                } else {
                    cur
                }
            });
            // Ohne Zufall ist das die neue „richtige“ Reihenfolge (auch nach Zufall an/aus)
            if !s.shuffle {
                s.original = s.queue.clone();
            }
        }
        self.sync_queue();
        self.sync_player();
    }

    /// „Leeren“: nur der laufende Song bleibt
    pub fn queue_clear(self: &Arc<Self>) {
        if self.together_intercept(together::Ctl::Clear) {
            return;
        }
        self.queue_clear_now();
    }

    fn queue_clear_now(self: &Arc<Self>) {
        {
            let mut s = self.state.lock().unwrap();
            let current = s.current().cloned();
            s.queue = current.into_iter().collect();
            s.index = if s.queue.is_empty() { None } else { Some(0) };
            s.original = s.queue.clone();
        }
        self.sync_queue();
        self.sync_player();
    }

    pub(crate) fn sync_queue(self: &Arc<Self>) {
        self.save_resume();
        let tracks: Vec<Track> = self.state.lock().unwrap().queue.clone();
        let app = self.clone();
        self.ui(move |ui| {
            let rows: Vec<TrackRow> = tracks.iter().map(pages::track_row).collect();
            let model = Rc::new(VecModel::from(rows));
            ui.global::<Queue>().set_tracks(ModelRc::from(model.clone()));
            covers::fill(&app, &model, tracks.iter().map(covers::cover_url).collect());
        });
    }

    pub fn play_list(self: &Arc<Self>, tracks: Vec<Track>, index: usize) {
        self.refocus_keys();
        // Im Raum als Mitglied: der angeklickte Song kommt in die gemeinsame Warteschlange
        if self.together_member().is_some() {
            if let Some(track) = tracks.get(index).cloned() {
                self.together_intercept(together::Ctl::Add { tracks: vec![track], next: false });
            }
            return;
        }
        // Neue Warteschlange: gehört erst zu einem Kontext, wenn der Aufrufer ihn merkt (home.rs)
        *self.home.context.lock().unwrap() = None;
        let shuffle_on = self.state.lock().unwrap().shuffle;
        let mut ctx = if shuffle_on { self.shuffle_context() } else { None };
        {
            let mut s = self.state.lock().unwrap();
            s.original = tracks.clone();
            s.auto_from = None;
            if s.shuffle {
                let first = tracks[index].clone();
                let rest: Vec<Track> = tracks.into_iter().enumerate().filter(|(i, _)| *i != index).map(|(_, t)| t).collect();
                let rest = shuffle::order(rest, ctx.as_mut(), &first);
                s.queue = std::iter::once(first).chain(rest).collect();
                s.index = Some(0);
            } else {
                s.queue = tracks;
                s.index = Some(index);
            }
        }
        self.sync_queue();
        let i = self.state.lock().unwrap().index.unwrap_or(0);
        self.load(i, 0.0);
    }

    pub fn load(self: &Arc<Self>, index: usize, start_at: f64) {
        self.stats_flush();
        // Gegen Ende dieses Songs wieder den dann nächsten vorbereiten
        *self.preload_key.lock().unwrap() = None;
        let track = {
            let mut s = self.state.lock().unwrap();
            let Some(track) = s.queue.get(index).cloned() else { return };
            s.index = Some(index);
            s.position = start_at;
            s.duration = track.duration;
            s.loading = true;
            s.playing = false;
            s.error = None;
            s.error_retry = false;
            track
        };
        self.sync_player();
        // Spotify Premium: echt über Spotify (sonst weiter über YouTube Music)
        #[cfg(windows)]
        if self.can_play_on_spotify(&track) {
            self.engine.send(Command::Stop);
            let app = self.clone();
            let id = track.id.clone();
            self.rt.spawn(async move {
                if app.play_on_spotify(&id, start_at).await.is_err() {
                    let _ = slint::invoke_from_event_loop(move || {
                        if app.state.lock().unwrap().index == Some(index) {
                            app.spotify_stop();
                            app.load_audio(index, track, start_at);
                        }
                    });
                }
            });
            self.extend_with_autoplay();
            return;
        }
        #[cfg(windows)]
        self.spotify_stop();
        self.load_audio(index, track, start_at);
        self.extend_with_autoplay();
    }

    /// Über Wavelys eigenen Player laden
    fn load_audio(self: &Arc<Self>, index: usize, track: Track, start_at: f64) {
        self.load_audio_attempt(index, track, start_at, 0);
    }

    /// Bei vorübergehenden Fehlern (Internet weg, YouTube verweigert, Dienst nicht erreichbar)
    /// wird einmal still neu versucht, bevor eine Meldung erscheint. Gesperrte und gelöschte Songs
    /// werden übersprungen (kurzer Hinweis, dann der nächste).
    fn load_audio_attempt(self: &Arc<Self>, index: usize, track: Track, start_at: f64, attempt: u32) {
        let app = self.clone();
        let again = track.clone();
        let title = track.title.clone();
        let generation_before = self.state.lock().unwrap().generation;
        let context = format!("Song {}:{} „{}“ von {}", track.source, track.id, track.title, track.artist.as_deref().unwrap_or("?"));
        player::start_load(self, track, start_at, move |result| {
            let e = match result {
                Ok(generation) => {
                    let mut s = app.state.lock().unwrap();
                    if s.index == Some(index) {
                        s.generation = generation;
                    }
                    return;
                }
                Err(e) => e,
            };
            let still_current = move |app: &Arc<App>| {
                let s = app.state.lock().unwrap();
                s.index == Some(index) && s.generation == generation_before
            };
            if !still_current(&app) {
                return;
            }
            let handle = app.rt.clone();
            handle.spawn(async move {
                let problem = crate::problem::Problem::diagnosed(&format!("„{title}“ konnte nicht geladen werden"), &e).await;
                if attempt == 0 && problem.cause.temporary() {
                    tokio::time::sleep(std::time::Duration::from_millis(1500)).await;
                    let _ = slint::invoke_from_event_loop(move || {
                        if still_current(&app) {
                            app.load_audio_attempt(index, again, start_at, attempt + 1);
                        }
                    });
                    return;
                }
                let may_skip = problem.cause == crate::problem::Cause::Unavailable && app.may_skip_after_error();
                let skip = {
                    let mut s = app.state.lock().unwrap();
                    if s.index != Some(index) || s.generation != generation_before {
                        return;
                    }
                    s.loading = false;
                    // Titel steht schon in der Leiste darüber: hier nur Ursache und Hinweis
                    let service = match crate::problem::service_of(&e) {
                        "" => "YouTube",
                        service => service,
                    };
                    s.error = Some(problem.cause.short(service));
                    s.error_retry = problem.cause.retryable();
                    may_skip && s.skip_after_error(true)
                };
                problem.report_with("wiedergabe", context);
                app.sync_player();
                if skip {
                    let _ = slint::invoke_from_event_loop(move || {
                        if still_current(&app) {
                            app.toast(&format!("„{title}“ ist nicht verfügbar – weiter mit dem nächsten Song"), false);
                            app.next();
                        }
                    });
                } else {
                    app.send_presence();
                }
            });
        });
    }

    /// Nach einem Fehler selbst zum nächsten Song springen? Nicht als Mitglied im Raum (das würde
    /// für alle weiterschalten) und nicht in der Story (die bestimmt ihre Songs selbst).
    fn may_skip_after_error(&self) -> bool {
        self.together_member().is_none() && self.story_snapshot().is_none()
    }

    /// „Erneut versuchen“ in der Player-Leiste: laufenden Song an derselben Stelle neu laden
    pub fn retry_current(self: &Arc<Self>) {
        let (index, position) = {
            let mut s = self.state.lock().unwrap();
            s.error_streak = 0;
            (s.index, s.position)
        };
        if let Some(index) = index {
            self.load(index, position);
        }
    }

    pub fn toggle_play(self: &Arc<Self>) {
        if self.together_intercept(together::Ctl::Toggle) {
            return;
        }
        self.toggle_play_now();
    }

    /// Wiedergabe in diesen Zustand bringen (nur wenn nötig umschalten)
    pub fn set_playing_now(self: &Arc<Self>, on: bool) {
        let playing = self.state.lock().unwrap().playing;
        if playing != on {
            self.toggle_play_now();
        }
    }

    fn toggle_play_now(self: &Arc<Self>) {
        let (has, playing, generation) = {
            let s = self.state.lock().unwrap();
            (s.current().is_some(), s.playing, s.generation)
        };
        if !has {
            return;
        }
        if generation == 0 {
            // Noch nichts geladen (z. B. nach Neustart)
            let (i, pos) = {
                let s = self.state.lock().unwrap();
                (s.index.unwrap_or(0), s.position)
            };
            self.load(i, pos);
            return;
        }
        #[cfg(windows)]
        if self.spotify_active() {
            self.spotify_command(if playing { "pause" } else { "resume" }, 0.0);
            self.state.lock().unwrap().playing = !playing;
            self.sync_player();
            self.send_presence();
            return;
        }
        self.engine.send(if playing { Command::Pause } else { Command::Play });
    }

    pub fn next(self: &Arc<Self>) {
        if self.together_intercept(together::Ctl::Next) {
            return;
        }
        let target = {
            let s = self.state.lock().unwrap();
            match s.index {
                Some(i) if i + 1 < s.queue.len() => Some(i + 1),
                _ if s.repeat == Repeat::All && !s.queue.is_empty() => Some(0),
                _ => None,
            }
        };
        match target {
            Some(i) => self.load(i, 0.0),
            None => {
                self.engine.send(Command::Pause);
            }
        }
    }

    pub fn previous(self: &Arc<Self>) {
        if self.together_intercept(together::Ctl::Prev) {
            return;
        }
        let (position, index) = {
            let s = self.state.lock().unwrap();
            (s.position, s.index.unwrap_or(0))
        };
        if position > 3.0 || index == 0 {
            self.seek(0.0);
        } else {
            self.load(index - 1, 0.0);
        }
    }

    pub fn seek(self: &Arc<Self>, seconds: f64) {
        if self.together_intercept(together::Ctl::Seek(seconds)) {
            return;
        }
        self.seek_now(seconds);
    }

    fn seek_now(self: &Arc<Self>, seconds: f64) {
        let duration = {
            let mut s = self.state.lock().unwrap();
            s.position = seconds;
            s.duration
        };
        self.ui(move |ui| show_position(ui, seconds, duration));
        #[cfg(windows)]
        if self.spotify_active() {
            self.spotify_command("seek", (seconds * 1000.0).round());
            return;
        }
        self.engine.send(Command::Seek(seconds));
        self.send_presence();
    }

    pub fn set_volume(self: &Arc<Self>, volume: f32) {
        let gain = {
            let mut s = self.state.lock().unwrap();
            s.volume = volume;
            s.muted = false;
            player::gain(s.volume, s.muted)
        };
        self.settings.lock().unwrap().volume = volume;
        self.save_settings();
        self.engine.set_gain(gain);
        #[cfg(windows)]
        if self.spotify_active() {
            self.spotify_command("volume", gain as f64);
        }
        let app = self.clone();
        self.ui(move |ui| {
            let p = ui.global::<Player>();
            p.set_volume(volume);
            p.set_muted(false);
        });
        drop(app);
    }

    pub fn toggle_mute(self: &Arc<Self>) {
        let gain = {
            let mut s = self.state.lock().unwrap();
            s.muted = !s.muted;
            player::gain(s.volume, s.muted)
        };
        self.engine.set_gain(gain);
        self.sync_player();
    }

    /// Wissen für Smart Shuffle (None = Smart Shuffle aus, echter Zufall)
    pub fn shuffle_context(&self) -> Option<shuffle::Context> {
        if !self.settings.lock().unwrap().smart_shuffle {
            return None;
        }
        let recent = self
            .history
            .lock()
            .unwrap()
            .iter()
            .take(shuffle::RECENT_COUNT)
            .enumerate()
            .map(|(ago, e)| (shuffle::track_key(&e.track), ago))
            .rev() // bei Doppelten zählt das neueste
            .collect();
        // Likes gibt es (bisher) nur bei YouTube Music
        let liked = self.liked.lock().unwrap().iter().map(|id| format!("youtube:{id}")).collect();
        Some(shuffle::Context { recent, liked, before: Vec::new() })
    }

    /// Startsong für „Zufall“ auf einer Seite: bei Smart Shuffle der erste der klugen Reihenfolge
    pub fn shuffle_start(&self, tracks: &[Track]) -> usize {
        match self.shuffle_context() {
            Some(ctx) => {
                let first = shuffle::smart_shuffled(tracks.to_vec(), &ctx).into_iter().next();
                first.and_then(|f| tracks.iter().position(|t| t.source == f.source && t.id == f.id)).unwrap_or(0)
            }
            None => rand::random_range(0..tracks.len()),
        }
    }

    pub fn toggle_shuffle(self: &Arc<Self>) {
        let mut ctx = self.shuffle_context();
        {
            let mut s = self.state.lock().unwrap();
            s.shuffle = !s.shuffle;
            if let Some(i) = s.index {
                let current = s.queue[i].clone();
                if s.shuffle {
                    let rest: Vec<Track> = s.queue.iter().enumerate().filter(|(j, _)| *j != i).map(|(_, t)| t.clone()).collect();
                    let rest = shuffle::order(rest, ctx.as_mut(), &current);
                    s.queue = std::iter::once(current).chain(rest).collect();
                    s.index = Some(0);
                } else {
                    let original = s.original.clone();
                    let position = original.iter().position(|t| t.id == current.id).unwrap_or(0);
                    if !original.is_empty() {
                        s.queue = original;
                        s.index = Some(position);
                    }
                }
            }
        }
        self.sync_queue();
        self.sync_player();
    }

    pub fn cycle_repeat(self: &Arc<Self>) {
        {
            let mut s = self.state.lock().unwrap();
            s.repeat = match s.repeat {
                Repeat::Off => Repeat::All,
                Repeat::All => Repeat::One,
                Repeat::One => Repeat::Off,
            };
        }
        self.sync_player();
    }

    /// Nach dem Ende der Warteschlange passende Songs anhängen (YouTube-Radio)
    fn extend_with_autoplay(self: &Arc<Self>) {
        if !self.settings.lock().unwrap().autoplay || self.autoplay_blocked.load(Ordering::Relaxed) {
            return;
        }
        let seed = {
            let s = self.state.lock().unwrap();
            let near_end = s.index.is_some_and(|i| i + 2 >= s.queue.len());
            if !near_end || s.repeat != Repeat::Off {
                return;
            }
            match s.current() {
                Some(t) if t.source != "local" => t.clone(),
                _ => return,
            }
        };
        let app = self.clone();
        self.rt.spawn(async move {
            // SoundCloud: ähnliche SoundCloud-Songs, sonst YouTube-Radio
            let soundcloud = if seed.source == "soundcloud" {
                services::soundcloud::soundcloud_related(&app.soundcloud, seed.id.clone()).await.ok()
            } else {
                None
            };
            let radio: Vec<Track> = match soundcloud {
                Some(list) if !list.is_empty() => list.into_iter().map(Track::from).collect(),
                _ => {
                    let Ok(video) = app.resolve_video(&seed).await else { return };
                    let Ok(mut radio) = services::ytm::ytm_radio(&app.ytm, video).await else { return };
                    if app.hide_ai() {
                        radio = services::ytm::hide_ai(&app.ytm, radio).await;
                    }
                    radio.into_iter().map(Track::from).collect()
                }
            };
            {
                let mut s = app.state.lock().unwrap();
                let known: std::collections::HashSet<String> = s.queue.iter().map(|t| t.id.clone()).collect();
                let fresh: Vec<Track> = radio.into_iter().filter(|t| !known.contains(&t.id)).take(20).collect();
                if fresh.is_empty() {
                    return;
                }
                if s.auto_from.is_none() {
                    s.auto_from = Some(s.queue.len());
                }
                s.queue.extend(fresh);
            }
            app.sync_queue();
        });
    }

    fn on_audio(self: &Arc<Self>, event: Event) {
        match event {
            Event::Started { generation, duration } => {
                {
                    let mut s = self.state.lock().unwrap();
                    if generation != s.generation {
                        return;
                    }
                    s.loading = false;
                    s.playing = true;
                    s.error_streak = 0;
                    if duration > 0.0 {
                        s.duration = duration;
                    }
                }
                self.started_playing();
                self.sync_player();
                self.send_presence();
                self.together_started();
            }
            Event::Position { generation, seconds } => {
                let (position, duration) = {
                    let mut s = self.state.lock().unwrap();
                    if generation != s.generation {
                        return;
                    }
                    s.position = seconds;
                    (seconds, s.duration)
                };
                self.stats_progress(position);
                self.lyrics_progress(position);
                // Gleich nach dem Start die nächsten Songs vorbereiten (für schnelles Weiterschalten),
                // kurz vor Schluss noch einmal nachsehen
                if duration > 30.0 && duration - position < 25.0 {
                    player::preload_next(self, true);
                } else if position >= 2.0 {
                    player::preload_next(self, false);
                }
                if self.last_resume_save.lock().unwrap().elapsed().as_secs() >= 5 {
                    self.save_resume();
                }
                self.resume_progress(position);
                let app = self.clone();
                self.ui(move |ui| {
                    #[cfg(windows)]
                    app.sync_mini();
                    show_position(ui, position, duration);
                });
            }
            Event::Playing(playing) => {
                self.state.lock().unwrap().playing = playing;
                if !playing {
                    self.resume_paused();
                }
                self.send_presence();
                self.ui(move |ui| ui.global::<Player>().set_playing(playing));
            }
            Event::Ended { generation } => {
                let repeat_one = {
                    let s = self.state.lock().unwrap();
                    if generation != s.generation {
                        return;
                    }
                    s.repeat == Repeat::One
                };
                // Im Raum bestimmt der Gastgeber, was als Nächstes kommt
                if self.together_member().is_some() {
                    self.state.lock().unwrap().playing = false;
                    self.sync_player();
                    return;
                }
                if self.consume_end_of_track() {
                    self.state.lock().unwrap().playing = false;
                    self.sync_player();
                    return;
                }
                if repeat_one {
                    let i = self.state.lock().unwrap().index.unwrap_or(0);
                    self.load(i, 0.0);
                } else {
                    self.next();
                }
            }
            Event::Measured { generation, lufs } => {
                let key = {
                    let s = self.state.lock().unwrap();
                    if generation != s.generation {
                        return;
                    }
                    s.current().map(|t| format!("{}:{}", t.source, t.id))
                };
                if let Some(key) = key {
                    let map = {
                        let mut map = self.loudness.lock().unwrap();
                        map.insert(key, (lufs * 10.0).round() / 10.0);
                        // Höchstens 3000 Songs merken
                        if map.len() > 3000 {
                            if let Some(k) = map.keys().next().cloned() {
                                map.remove(&k);
                            }
                        }
                        map.clone()
                    };
                    self.store.save_loudness(&map);
                }
            }
            Event::Error { generation, message } => {
                let may_skip = self.may_skip_after_error();
                let skip = {
                    let mut s = self.state.lock().unwrap();
                    if generation != s.generation {
                        return;
                    }
                    s.loading = false;
                    s.playing = false;
                    let problem = crate::problem::Problem::quick("Der Song konnte nicht abgespielt werden", &message);
                    let context = s.current().map(|t| format!("Song {}:{} „{}“", t.source, t.id, t.title)).unwrap_or_default();
                    problem.report_with("wiedergabe", context);
                    // Ohne bekannte Ursache: einfacher Satz statt „Etwas ist schiefgelaufen“
                    s.error = Some(match problem.cause {
                        crate::problem::Cause::Other => "Konnte nicht abgespielt werden".into(),
                        cause => cause.short(match crate::problem::service_of(&message) {
                            "" => "YouTube",
                            service => service,
                        }),
                    });
                    s.error_retry = problem.cause.retryable();
                    s.skip_after_error(may_skip)
                };
                self.sync_player();
                if skip {
                    self.next();
                } else {
                    // Angehalten: auch bei Discord nichts mehr anzeigen
                    self.send_presence();
                }
            }
        }
    }

    // --- Speichern -----------------------------------------------------------

    pub fn save_resume(self: &Arc<Self>) {
        // Während der Story die Warteschlange von vorher speichern (nicht die Story-Musik)
        let snapshot = self.story_snapshot();
        let resume = {
            let s = self.state.lock().unwrap();
            let (queue, index, position, shuffle, repeat) = match &snapshot {
                Some(snap) => (&snap.queue, snap.index, snap.position, snap.shuffle, snap.repeat),
                None => (&s.queue, s.index, s.position, s.shuffle, s.repeat),
            };
            let index = index.unwrap_or(0);
            // Höchstens 300 Songs rund um den aktuellen
            let start = index.saturating_sub(50);
            store::Resume {
                queue: queue.iter().skip(start).take(300).cloned().collect(),
                index: index - start,
                position: position.floor(),
                shuffle,
                repeat,
            }
        };
        *self.last_resume_save.lock().unwrap() = std::time::Instant::now();
        self.store.save_resume(&resume);
        self.home_progress();
    }

    fn restore_resume(self: &Arc<Self>) {
        let resume = self.store.resume();
        if resume.queue.is_empty() {
            return;
        }
        {
            let mut s = self.state.lock().unwrap();
            s.index = Some(resume.index.min(resume.queue.len() - 1));
            s.original = resume.queue.clone();
            s.queue = resume.queue;
            s.position = resume.position;
            s.duration = s.current().map(|t| t.duration).unwrap_or(0.0);
            s.shuffle = resume.shuffle;
            s.repeat = resume.repeat;
        }
        self.sync_queue();
        self.sync_player();
        let (position, duration) = {
            let s = self.state.lock().unwrap();
            (s.position, s.duration)
        };
        self.ui(move |ui| show_position(ui, position, duration));
    }

    pub fn save_settings(self: &Arc<Self>) {
        let settings = self.settings.lock().unwrap().clone();
        self.store.save_settings(&settings);
    }

    /// Design und Akzentfarbe anwenden
    pub fn apply_appearance(self: &Arc<Self>) {
        let (theme, accent, all_buttons, eq_active, animations) = {
            let s = self.settings.lock().unwrap();
            (s.theme.clone(), s.accent.clone(), s.all_player_buttons, s.eq_enabled, s.animations)
        };
        let dark = match theme.as_str() {
            "light" => false,
            "system" => host::system_dark(),
            _ => true,
        };
        let color = parse_hex(&accent).unwrap_or(slint::Color::from_rgb_u8(0xff, 0x4f, 0x7b));
        let app = self.clone();
        self.ui(move |ui| {
            let t = ui.global::<Theme>();
            t.set_dark(dark);
            t.set_accent(color);
            t.set_motion(animations);
            let n = ui.global::<Nav>();
            n.set_all_buttons(all_buttons);
            n.set_eq_active(eq_active);
            #[cfg(windows)]
            app.sync_mini_theme();
        });
    }

    /// Hörstatistik: laufenden Song abschließen
    fn stats_flush(self: &Arc<Self>) {
        let Some(l) = self.listening.lock().unwrap().take() else { return };
        if l.listened < MIN_LISTENED {
            return;
        }
        let entry = serde_json::json!({
            "t": l.started_at,
            "s": l.listened.round() as u64,
            "d": l.track.duration.round() as u64,
            "src": l.track.source,
            "id": l.track.id,
            "title": l.track.title,
            "artist": l.track.artist,
            "album": l.track.album,
            "art": l.track.artwork_url,
        });
        self.store.append_plays(&[entry.clone()]);
        if self.account.logged_in().is_some() {
            self.plays_to_upload.lock().unwrap().push(entry);
        }
    }

    fn stats_progress(self: &Arc<Self>, position: f64) {
        let duration = self.state.lock().unwrap().duration;
        let mut pointed = None;
        let scrobble = {
            let mut listening = self.listening.lock().unwrap();
            let Some(l) = listening.as_mut() else { return };
            let delta = position - l.last_pos;
            if delta > 0.0 && delta < 5.0 {
                l.listened += delta;
            }
            l.last_pos = position;
            // Last.fm-Regel: länger als 30 s, gehört bis zur Hälfte oder 4 Minuten
            let length = if duration > 0.0 { duration } else { l.track.duration };
            // Punkte: lange genug am Stück gehört (Schwelle siehe points::threshold)
            if !l.pointed {
                match points::threshold(length) {
                    Some(min) if l.listened >= min => {
                        l.pointed = true;
                        pointed = Some(l.track.clone());
                    }
                    None => l.pointed = true,
                    _ => {}
                }
            }
            if !l.scrobbled && length >= 30.0 && l.listened >= (length / 2.0).min(240.0) {
                l.scrobbled = true;
                Some((l.track.clone(), l.started_at))
            } else {
                None
            }
        };
        if let Some(track) = pointed {
            self.points_heard(track);
        }
        if let Some((track, started_at)) = scrobble {
            self.lastfm_scrobble(&track, started_at);
        }
    }

    fn lastfm_data(&self, track: &Track, started_at: u64) -> Option<services::lastfm::Scrobble> {
        let on = {
            let s = self.settings.lock().unwrap();
            s.lastfm_scrobble && s.module_on("lastfm")
        };
        if !on || std::env::var_os("WAVELY_TEST_STEPS").is_some() {
            return None;
        }
        let artist = track
            .artists
            .first()
            .map(|a| a.name.clone())
            .unwrap_or_else(|| track.artist.clone().unwrap_or_default().split(',').next().unwrap_or("").trim().to_string());
        (!artist.is_empty()).then(|| services::lastfm::Scrobble {
            artist,
            title: track.title.clone(),
            album: track.album.clone(),
            duration: (track.duration > 0.0).then(|| track.duration.round() as u64),
            timestamp: started_at / 1000,
        })
    }

    fn lastfm_now_playing(self: &Arc<Self>, track: &Track) {
        let Some(data) = self.lastfm_data(track, store::now_ms()) else { return };
        let lastfm = self.lastfm.clone();
        self.rt.spawn(async move {
            let _ = services::lastfm::lastfm_now_playing(&lastfm, data).await;
        });
    }

    fn lastfm_scrobble(self: &Arc<Self>, track: &Track, started_at: u64) {
        let Some(data) = self.lastfm_data(track, started_at) else { return };
        let lastfm = self.lastfm.clone();
        self.rt.spawn(async move {
            let _ = services::lastfm::lastfm_scrobble(&lastfm, data).await;
        });
    }

    /// Song läuft wirklich: Verlauf und Statistik
    fn started_playing(self: &Arc<Self>) {
        // Hintergrundmusik der Story zählt nicht (Statistik, Verlauf, Last.fm, YouTube-Verlauf)
        if self.story_music_active() {
            return;
        }
        let Some(track) = self.state.lock().unwrap().current().cloned() else { return };
        self.stats_flush();
        // Echte YouTube-Music-Songs auch im YouTube-Verlauf speichern
        if track.source == "youtube" && self.yt_logged_in.load(Ordering::Relaxed) && self.settings.lock().unwrap().sync_you_tube_history {
            let app = self.clone();
            let id = track.id.clone();
            self.rt.spawn(async move {
                let _ = services::ytm::ytm_report_play(&app.ytm, id).await;
            });
        }
        let now = store::now_ms();
        *self.listening.lock().unwrap() = Some(Listening { track: track.clone(), started_at: now, listened: 0.0, last_pos: 0.0, scrobbled: false, pointed: false });
        self.lastfm_now_playing(&track);
        let history = {
            let mut h = self.history.lock().unwrap();
            // Derselbe Song direkt nochmal innerhalb einer Minute: nicht doppelt eintragen
            let repeat = h.first().is_some_and(|e| e.track.id == track.id && now - e.played_at < 60_000);
            if !repeat {
                h.insert(0, store::HistoryEntry { track, played_at: now });
                h.truncate(store::MAX_HISTORY);
            }
            h.clone()
        };
        self.store.save_history(&history);
        // Offene Seitenfelder zum neuen Song aktualisieren
        let panel = self.panel.lock().unwrap().clone();
        let app = self.clone();
        let _ = slint::invoke_from_event_loop(move || match panel.as_str() {
            "lyrics" => app.show_lyrics(),
            "history" => app.show_history(),
            _ => {}
        });
    }

}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let testing = std::env::var_os("WAVELY_TEST_STEPS").is_some() || std::env::var_os("WAVELY_TEST_PLAY").is_some();
    // Zweiter Start: an die laufende Wavely weitergeben (z. B. Einladungslink) und beenden
    if !testing && instance::forward_to_running() {
        return Ok(());
    }
    // „--quit“ (vom Installer): keine Wavely gelaufen, also nichts zu beenden
    if std::env::args().any(|a| a == "--quit") {
        return Ok(());
    }
    let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build()?;
    let paths = host::Paths::init()?;
    errorlog::install_panic_hook(&paths.data);
    let ytdlp = YtDlp::init(&paths)?;
    let ytm = Arc::new(Ytm::new(&paths, ytdlp)?);

    let store = store::Store::new(&paths);
    let settings = store.settings();

    let ui = AppWindow::new()?;
    ui.global::<Nav>().set_collapsed(settings.sidebar_collapsed);

    let app_slot: Arc<Mutex<Option<Arc<App>>>> = Arc::new(Mutex::new(None));
    let slot = app_slot.clone();
    let engine = Engine::start(move |event| {
        if let Some(app) = slot.lock().unwrap().clone() {
            app.on_audio(event);
        }
    });

    let points = points::Points::load(&store);
    let devices = devices::Devices::load(&store);
    let home = home::HomeState::load(&store);
    let auto = auto_playlists::AutoState::load(&store);
    let app = Arc::new(App {
        ui: ui.as_weak(),
        rt: rt.handle().clone(),
        engine,
        ytm,
        state: Mutex::new(State { volume: settings.volume, ..Default::default() }),
        covers: covers::Covers::default(),
        view: Mutex::new("home".into()),
        stacks: Mutex::new(Default::default()),
        liked: Mutex::new(Default::default()),
        liked_songs: Mutex::new(Vec::new()),
        yt_playlists: Mutex::new(Vec::new()),
        sp_playlists: Mutex::new(Vec::new()),
        remote_playlists_at: Mutex::new(None),
        playlists: Mutex::new(playlists::Playlists::load(&store)),
        charts: Mutex::new(None),
        charts_loading: AtomicBool::new(false),
        menu: Mutex::new(None),
        toast_token: AtomicU64::new(0),
        toast_retry: Mutex::new(None),
        error_reports: Mutex::new(Default::default()),
        dialog_target: Mutex::new(None),
        dialog_tracks: Mutex::new(Vec::new()),
        page: Mutex::new(Default::default()),
        page_token: AtomicU64::new(0),
        yt_logged_in: AtomicBool::new(false),
        yt_checking: AtomicBool::new(true),
        yt_renewed: Default::default(),
        history: Mutex::new(load_history(&store)),
        settings: Mutex::new(settings.clone()),
        account: account::Account::new(&paths),
        friends: Default::default(),
        shared: Default::default(),
        paths: paths.clone(),
        local_tracks: Mutex::new(Vec::new()),
        offline: offline::Offline::new(&paths),
        soundcloud: Arc::new(services::soundcloud::SoundCloud::new(&paths)?),
        spotify: Arc::new(services::spotify::Spotify::new(&paths)?),
        #[cfg(windows)]
        spotify_playback: Default::default(),
        lastfm: Arc::new(services::lastfm::LastFm::new(&paths)?),
        sleep_until: Mutex::new(None),
        recap_range: Mutex::new("month".into()),
        settings_tab: Mutex::new("account".into()),
        scroll: Default::default(),
        more_menu_at: Default::default(),
        page_cache: Default::default(),
        update: Mutex::new(None),
        versions: Mutex::new(Vec::new()),
        room: Mutex::new(None),
        room_generation: AtomicU64::new(0),
        autoplay_blocked: AtomicBool::new(false),
        mini_cover_key: Mutex::new(None),
        preloaded: Mutex::new(None),
        preload_key: Mutex::new(None),
        player_cover: Mutex::new(None),
        big_cover: Mutex::new(None),
        sleep_end_of_track: AtomicBool::new(false),
        sleep_token: AtomicU64::new(0),
        loudness: Mutex::new(store.loudness()),
        matches: resolve::Matches::new(&paths),
        presence: Default::default(),
        panel: Mutex::new(String::new()),
        panel_tracks: Mutex::new(Vec::new()),
        panel_rows: Mutex::new(Vec::new()),
        lyrics: Mutex::new(Default::default()),
        local_loading: Mutex::new(false),
        local_watcher: Default::default(),
        sync_generation: AtomicU64::new(0),
        sync_status: Mutex::new(String::new()),
        account_busy: Mutex::new(false),
        account_error: Mutex::new(None),
        plays_to_upload: Mutex::new(Vec::new()),
        store,
        listening: Mutex::new(None),
        last_resume_save: Mutex::new(std::time::Instant::now()),
        story: Default::default(),
        points,
        devices,
        home,
        auto,
    });
    *app_slot.lock().unwrap() = Some(app.clone());
    errorlog::start(&app);
    app.engine.set_gain(player::gain(settings.volume, false));
    app.apply_appearance();
    app.restore_resume();
    app.restore_home_context();
    // Tests laufen stumm und außerhalb des sichtbaren Bildschirms (stören niemanden)
    if std::env::var("WAVELY_TEST_PLAY").is_ok() || std::env::var("WAVELY_TEST_STEPS").is_ok() {
        app.state.lock().unwrap().muted = true;
        app.engine.set_gain(0.0);
        ui.window().set_position(slint::PhysicalPosition::new(-20000, 0));
        let weak = ui.as_weak();
        slint::Timer::single_shot(std::time::Duration::from_millis(1), move || {
            if let Some(ui) = weak.upgrade() {
                ui.window().set_position(slint::PhysicalPosition::new(-20000, 0));
            }
        });
    }

    let p = ui.global::<Player>();
    let a = app.clone();
    p.on_toggle_play(move || a.toggle_play());
    let a = app.clone();
    p.on_retry(move || a.retry_current());
    let a = app.clone();
    ui.global::<Toast>().on_retry(move || a.toast_retry_clicked());
    let a = app.clone();
    p.on_next(move || a.next());
    let a = app.clone();
    p.on_previous(move || a.previous());
    let a = app.clone();
    p.on_seek(move |v| a.seek(v as f64));
    let a = app.clone();
    p.on_set_volume(move |v| a.set_volume(v));
    let a = app.clone();
    p.on_toggle_mute(move || a.toggle_mute());
    let a = app.clone();
    p.on_toggle_shuffle(move || a.toggle_shuffle());
    let a = app.clone();
    p.on_cycle_repeat(move || a.cycle_repeat());

    let y = ui.global::<YouTube>();
    let a = app.clone();
    y.on_login(move || {
        #[cfg(windows)]
        a.youtube_login();
    });
    let a = app.clone();
    y.on_search(move |q| {
        let q = q.trim().to_string();
        if q.is_empty() {
            return;
        }
        // Neue Suche ersetzt eine angezeigte Suche
        let page = match a.current_view().as_str() {
            "soundcloud" => nav::PageKind::Sc(soundcloud_view::ScPage::Search(q)),
            "spotify" => nav::PageKind::Sp(spotify_view::SpPage::Search(q)),
            _ => nav::PageKind::Yt(youtube::YtPage::Search(q)),
        };
        let searching = matches!(
            a.current_page(),
            Some(nav::PageKind::Yt(youtube::YtPage::Search(_)))
                | Some(nav::PageKind::Sc(soundcloud_view::ScPage::Search(_)))
                | Some(nav::PageKind::Sp(spotify_view::SpPage::Search(_)))
        );
        if searching {
            a.replace_top(page);
        } else {
            a.open(page);
        }
    });

    let pg = ui.global::<Page>();
    let a = app.clone();
    pg.on_back(move || a.back());
    let a = app.clone();
    pg.on_refresh(move || a.refresh_page());
    let a = app.clone();
    pg.on_play(move |row| a.page_play(row as usize));
    let a = app.clone();
    pg.on_card(move |row, card| a.page_card(row as usize, card as usize));
    let a = app.clone();
    pg.on_card_open(move |row, card| a.page_card_open(row as usize, card as usize));
    let a = app.clone();
    pg.on_action(move |id| a.page_action(&id));
    let a = app.clone();
    pg.on_action_at(move |id, x, y, top| {
        // Stelle des Knopfs merken: Menüs, die er öffnet, gehen dort auf (home.rs)
        *a.home.menu_at.lock().unwrap() = (x, y, top);
        a.page_action(&id);
    });
    let a = app.clone();
    pg.on_input(move |id, value| a.setting_input(&id, &value));
    let a = app.clone();
    pg.on_track_menu(move |row, x, y| {
        let Some((track, index)) = a.page_track(row as usize) else { return };
        let playlist = match a.current_page() {
            Some(nav::PageKind::Playlist(id)) => {
                // Angezeigte Zeile ≠ Eintrag, wenn Doppelte zusammengefasst sind
                let item = a.playlists.lock().unwrap().get(&id).and_then(|p| p.items.iter().position(|i| dedupe::same_entry(&i.track, &track)));
                Some((id, item.unwrap_or(index)))
            }
            _ => None,
        };
        let yt_playlist = a.own_youtube_playlist();
        a.open_track_menu(menu::MenuContext { track, queue_index: None, playlist, yt_playlist }, x, y);
    });

    let q = ui.global::<Queue>();
    let a = app.clone();
    q.on_jump(move |i| a.queue_jump(i as usize));
    let a = app.clone();
    q.on_move(move |from, to| a.queue_move(from as usize, to as usize));
    let a = app.clone();
    q.on_clear(move || a.queue_clear());
    let a = app.clone();
    q.on_menu(move |i, x, y| {
        let track = a.state.lock().unwrap().queue.get(i as usize).cloned();
        if let Some(track) = track {
            a.open_track_menu(menu::MenuContext { track, queue_index: Some(i as usize), playlist: None, yt_playlist: None }, x, y);
        }
    });

    // Ziehen & Ablegen (Songs und Dateien aus dem Explorer)
    dragdrop::install(&app, &ui);

    let m = ui.global::<Menu>();
    let a = app.clone();
    m.on_pick(move |id| a.menu_pick(&id));
    let a = app.clone();
    m.on_close(move || a.close_menu());

    let d = ui.global::<Dialog>();
    let a = app.clone();
    d.on_confirm(move |value| a.dialog_confirm(value.to_string()));
    let a = app.clone();
    d.on_cancel(move || {
        a.dialog_tracks.lock().unwrap().clear();
        a.ui(|ui| {
            let d = ui.global::<Dialog>();
            d.set_open(false);
            d.set_message(Default::default());
        })
    });

    let side = ui.global::<Side>();
    let a = app.clone();
    side.on_play(move |row| a.panel_play(row as usize));
    let a = app.clone();
    side.on_menu(move |row, x, y| a.panel_menu(row as usize, x, y));
    let a = app.clone();
    side.on_lyric_clicked(move |line| a.lyrics_seek(line as usize));

    let fb = ui.global::<Feedback>();
    let a = app.clone();
    fb.on_send(move |kind, text, contact, info| a.send_feedback(kind.to_string(), text.to_string(), contact.to_string(), info));

    let st = ui.global::<SettingsTabs>();
    st.set_tabs(ModelRc::from(Rc::new(VecModel::from(
        settings::TABS.iter().map(|(id, label, _)| NavItem { id: (*id).into(), label: (*label).into(), icon: Default::default() }).collect::<Vec<_>>(),
    ))));
    let a = app.clone();
    st.on_select(move |tab| {
        *a.settings_tab.lock().unwrap() = tab.to_string();
        if let Some(ui) = a.ui.upgrade() {
            ui.global::<SettingsTabs>().set_current(tab);
        }
        a.render();
    });

    let n = ui.global::<Nav>();
    let a = app.clone();
    n.on_together_menu(move |x, y| a.open_together_menu(x, y));
    let a = app.clone();
    n.on_toggle_panel(move |panel| a.toggle_panel(&panel));
    let a = app.clone();
    n.on_sleep_menu(move |x, y| a.open_sleep_menu(x, y));
    let a = app.clone();
    n.on_more_menu(move |x, y| a.open_more_menu(x, y));
    let a = app.clone();
    n.on_mini_player(move || {
        #[cfg(windows)]
        a.open_mini_player();
    });
    let a = app.clone();
    n.on_key(move |key, ctrl, shift| a.key_pressed(&key, ctrl, shift));
    let a = app.clone();
    n.on_select(move |view| a.show_view(&view));
    let a = app.clone();
    n.on_open_playlist(move |id| a.open(nav::PageKind::Playlist(id.to_string())));
    let a = app.clone();
    n.on_open_auto(move |id| {
        if let Some(auto) = auto_playlists::find(&id) {
            a.open(nav::PageKind::Auto(auto.id));
        }
    });
    let a = app.clone();
    n.on_new_playlist(move || {
        a.dialog_tracks.lock().unwrap().clear();
        a.ask_playlist_name(None);
    });

    story::wire(&app, &ui);
    let a = app.clone();
    p.on_open_artist(move || {
        a.set_expanded(false);
        a.open_current_artist();
    });
    let a = app.clone();
    p.on_toggle_expanded(move || a.toggle_expanded());
    let a = app.clone();
    p.on_open_video(move || a.open_current_video());
    let a = app.clone();
    ui.global::<ColorPick>().on_apply(move |c| {
        a.setting_input("accent", &format!("#{:02x}{:02x}{:02x}", c.red(), c.green(), c.blue()));
    });
    let a = app.clone();
    ui.global::<YouTube>().on_account_menu(move |x, y| a.open_account_menu(x, y));
    let a = app.clone();
    ui.global::<Nav>().on_device_menu(move |x, y| a.open_device_menu(x, y));
    let a = app.clone();
    p.on_playlist_menu(move |x, y, top| a.open_playlist_menu(x, y, top));
    let a = app.clone();
    p.on_toggle_like(move || {
        let track = a.state.lock().unwrap().current().cloned();
        if let Some(track) = track {
            a.toggle_like(track);
        }
    });

    let a = app.clone();
    pg.on_login(move |name, email, password, mode| {
        let name = (mode == "register").then(|| name.to_string());
        a.account_login(email.to_string(), password.to_string(), name);
    });
    let a = app.clone();
    pg.on_reset_password(move |email| a.account_reset(email.to_string()));
    let a = app.clone();
    pg.on_select(move |row, x, y, top| a.setting_select(row as usize, x, y, top));
    let a = app.clone();
    pg.on_eq_band(move |band, db| a.set_eq_band(band as usize, db));

    app.playlists_changed_local();
    app.auto_sidebar();
    app.auto_check(false);
    app.apply_sound();
    app.apply_global_shortcuts();
    app.local_scan();
    app.apply_quality();
    // Nimmt YouTube die Anmeldung für einen Ab-18-Song nicht an: im unsichtbaren Browser auffrischen
    let weak = Arc::downgrade(&app);
    app.ytm.ytdlp.on_refresh_login(Box::new(move || {
        let (tx, rx) = tokio::sync::oneshot::channel();
        if let Some(app) = weak.upgrade() {
            let _ = slint::invoke_from_event_loop(move || app.youtube_refresh(move |ok| drop(tx.send(ok))));
        }
        rx
    }));
    app.start_sync();
    app.apply_modules();
    let start_view = {
        let s = app.settings.lock().unwrap();
        // Ansichten, die es nur am Handy gibt: Startseite
        if nav::is_view(&s.start_view) && s.module_on(&s.start_view) { s.start_view.clone() } else { "home".into() }
    };
    app.show_view(if start_view.is_empty() { "home" } else { &start_view });
    app.yt_init();
    // Spotify-Playlists schon vor dem ersten Öffnen der Auswahl (YouTube lädt yt_init)
    app.refresh_remote_playlists();


    // Update-Hinweis: „Jetzt installieren“
    let a = app.clone();
    ui.global::<UpdateNotice>().on_install(move || a.install_update());

    // Nach Updates suchen: kurz nach dem Start, danach alle 4 Stunden (nicht in Tests)
    if !testing {
        let a = app.clone();
        rt.spawn(async move {
            tokio::time::sleep(std::time::Duration::from_secs(8)).await;
            loop {
                if a.settings.lock().unwrap().auto_update_check {
                    a.check_update(false);
                }
                tokio::time::sleep(std::time::Duration::from_secs(4 * 3600)).await;
            }
        });
    }

    // yt-dlp aktuell halten, liegengebliebene Scrobbles nachreichen
    let a = app.clone();
    rt.spawn(async move {
        services::lastfm::flush_pending(&a.lastfm).await;
        a.ytm.update_tools().await;
    });

    if let Ok(query) = std::env::var("WAVELY_TEST_PLAY") {
        ui.global::<YouTube>().set_query(query.clone().into());
        app.yt_open(youtube::YtPage::Search(query));
    }

    if let Ok(steps) = std::env::var("WAVELY_TEST_STEPS") {
        run_test_steps(app.clone(), steps);
    }

    // Windows-Anbindung, sobald das Fenster existiert
    ui.show()?;
    // Zweite Starts: Fenster nach vorn, Einladungslink übernehmen
    if !testing {
        let a = app.clone();
        instance::listen(move |args| {
            // Installer/Update: laufende Wavely sauber beenden (speichert wie „Beenden“ im Infobereich)
            if args.iter().any(|arg| arg == "--quit") {
                let _ = slint::invoke_from_event_loop(|| {
                    let _ = slint::quit_event_loop();
                });
                return;
            }
            let a = a.clone();
            let _ = slint::invoke_from_event_loop(move || {
                #[cfg(windows)]
                a.bring_to_front();
                #[cfg(not(windows))]
                if let Some(ui) = a.ui.upgrade() {
                    ui.window().set_minimized(false);
                    let _ = ui.show();
                }
                if let Some(code) = args.iter().find_map(|arg| instance::code_from_link(arg)) {
                    a.together_join(code);
                }
            });
        });
    }
    if let Some(code) = std::env::args().find_map(|arg| instance::code_from_link(&arg)) {
        let a = app.clone();
        slint::Timer::single_shot(std::time::Duration::from_secs(2), move || a.together_join(code));
    }
    // Automatischer Start mit Windows: minimiert, wenn so eingestellt
    let autostarted = std::env::args().any(|a| a == "--autostart");
    if autostarted && app.settings.lock().unwrap().start_minimized {
        let a = app.clone();
        // Fenster-Handle gibt es erst nach dem Start der Ereignisschleife
        slint::Timer::single_shot(std::time::Duration::from_millis(100), move || {
            #[cfg(windows)]
            a.start_in_background();
            #[cfg(not(windows))]
            if let Some(ui) = a.ui.upgrade() {
                ui.window().set_minimized(true);
            }
        });
    }
    // Fenster schließen: im Infobereich weiterlaufen (Einstellung)
    #[cfg(windows)]
    {
        let a = app.clone();
        ui.window().on_close_requested(move || a.close_requested());
    }

    // Das Fenster entsteht erst, wenn die Ereignisschleife läuft
    #[cfg(windows)]
    {
        let a = app.clone();
        let weak = ui.as_weak();
        slint::Timer::single_shot(std::time::Duration::from_millis(50), move || {
            let Some(ui) = weak.upgrade() else { return };
            let handler = a.clone();
            win::init(ui.window(), move |action| {
                // Testfenster: Medientasten und Tastenkürzel gehören der echten App – sonst startet
                // ein Tastendruck im Testfenster unbemerkt die Wiedergabe (landet im Verlauf).
                // Fenster zeigen/beenden über das eigene Infobereich-Symbol geht.
                if testing && !matches!(action, "repaint" | "restored" | "show" | "quit") {
                    return;
                }
                let a = handler.clone();
                let action = action.to_string();
                let _ = slint::invoke_from_event_loop(move || a.windows_action(&action));
            });
            a.sync_player();
        });
    }
    slint::run_event_loop()?;
    #[cfg(windows)]
    {
        win::mini::close_player();
        win::tray::remove();
    }
    app.stats_flush();
    app.save_resume();
    // Auf anderen Geräten hier weiterhören können
    if app.resume_heard() {
        let a = app.clone();
        let _ = rt.block_on(async move { tokio::time::timeout(std::time::Duration::from_secs(2), a.resume_upload(false)).await });
    }
    // Für Freunde offline gehen
    {
        let a = app.clone();
        let _ = rt.block_on(async move { tokio::time::timeout(std::time::Duration::from_secs(2), a.friends_offline()).await });
    }
    // Raum verlassen (Gäste informieren)
    if app.room.lock().unwrap().is_some() {
        let a = app.clone();
        let _ = rt.block_on(async move { tokio::time::timeout(std::time::Duration::from_secs(3), a.together_leave_async()).await });
    }
    {
        let mut settings = app.settings.lock().unwrap();
        settings.sidebar_collapsed = ui.global::<Nav>().get_collapsed();
    }
    app.save_settings();
    app.engine.send(Command::Stop);
    app.presence.lock().unwrap().shutdown();
    // Wirklich beenden: hängende Hintergrund-Aufgaben dürfen den Prozess nicht am Leben halten
    // (sonst kann ein Update die exe nicht ersetzen)
    std::process::exit(0)
}


/// Test-Hilfe: WAVELY_TEST_STEPS="search=Daft Punk|4|card=3,0|5|back"
/// führt Schritte nacheinander aus (Zahl = Sekunden warten). Nur für automatische Tests.
fn run_test_steps(app: Arc<App>, steps: String) {
    let mut queue: std::collections::VecDeque<String> = steps.split('|').map(|s| s.trim().to_string()).collect();
    fn next(app: Arc<App>, mut queue: std::collections::VecDeque<String>) {
        let Some(step) = queue.pop_front() else { return };
        if let Ok(seconds) = step.parse::<f64>() {
            slint::Timer::single_shot(std::time::Duration::from_secs_f64(seconds), move || next(app, queue));
            return;
        }
        let (name, arg) = step.split_once('=').unwrap_or((step.as_str(), ""));
        let nums: Vec<usize> = arg.split(',').filter_map(|n| n.trim().parse().ok()).collect();
        match name {
            "search" => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.global::<YouTube>().invoke_search(arg.into());
                }
            }
            "card" if nums.len() == 2 => app.page_card(nums[0], nums[1]),
            // card-open=Zeile,Kachel: Titel einer „Weiterhören“-Kachel anklicken
            "card-open" if nums.len() == 2 => app.page_card_open(nums[0], nums[1]),
            "play" if !nums.is_empty() => app.page_play(nums[0]),
            "action" => app.page_action(arg),
            "back" => app.back(),
            // click=x,y: Mausklick an dieser Stelle (logische Pixel im Fenster)
            "click" if nums.len() == 2 => {
                if let Some(ui) = app.ui.upgrade() {
                    use slint::platform::{PointerEventButton, WindowEvent};
                    let position = slint::LogicalPosition::new(nums[0] as f32, nums[1] as f32);
                    ui.window().dispatch_event(WindowEvent::PointerMoved { position });
                    ui.window().dispatch_event(WindowEvent::PointerPressed { position, button: PointerEventButton::Left });
                    ui.window().dispatch_event(WindowEvent::PointerReleased { position, button: PointerEventButton::Left });
                }
            }
            "view" => app.show_view(arg),
            "menu" if !nums.is_empty() => {
                if let Some((track, _)) = app.page_track(nums[0]) {
                    app.open_track_menu(menu::MenuContext { track, queue_index: None, playlist: None, yt_playlist: None }, 600.0, 300.0);
                }
            }
            "pick" => app.menu_pick(arg),
            // Playlist-Knopf im Mini-Player (Menü ist modal: danach laufen keine Schritte mehr, bis es zu ist)
            #[cfg(windows)]
            "mini-playlist" => app.mini_playlist_menu(),
            // Bild der Oberfläche speichern (geht auch, wenn das Fenster außerhalb des Bildschirms liegt)
            "shot" => {
                if let Some(ui) = app.ui.upgrade() {
                    match ui.window().take_snapshot() {
                        Ok(pixels) => {
                            let _ = image::RgbaImage::from_raw(pixels.width(), pixels.height(), pixels.as_bytes().to_vec())
                                .map(|img| img.save(arg));
                        }
                        Err(e) => eprintln!("[test] Bild fehlgeschlagen: {e}"),
                    }
                }
            }
            "confirm" => app.dialog_confirm(arg.to_string()),
            // Fehler-Anzeigen prüfen (ohne echtes Netzproblem)
            "toast-problem" => {
                app.toast_problem_retry("test", "Die Suche hat nicht geklappt", arg, Some(|| eprintln!("[test] Erneut versuchen")));
            }
            "player-error" => {
                {
                    let mut s = app.state.lock().unwrap();
                    s.queue = vec![Track { id: "test".into(), title: "Testsong".into(), source: "youtube".into(), ..Default::default() }];
                    s.index = Some(0);
                    let problem = crate::problem::Problem::quick("", arg);
                    s.error = Some(problem.cause.short("YouTube"));
                    s.error_retry = problem.cause.retryable();
                }
                app.sync_player();
            }
            "page-error" => {
                let mut p = pages::PageData::default();
                p.title("Suche");
                p.error("YouTube", "Die Suche hat nicht geklappt", arg);
                let a = app.clone();
                app.ui(move |ui| pages::show(&a, ui, &p));
            }
            "admin-demo" => crate::admin_errors::demo(&app),
            "friends-demo" => friends::demo(&app),
            // Gemeinsame Playlist mit Beispieldaten: als Besitzer bzw. als Mitglied
            "shared-demo" => shared::demo(&app, arg != "member"),
            "resume-demo" => app.resume_demo(),
            "toast-click" => app.toast_retry_clicked(),
            "points-demo" => points::demo(&app),
            // Playlist-Auswahl mit vielen Playlists von YouTube und Spotify
            // YouTube-Playlist öffnen und als eigene behandeln (ohne Anmeldung; Speichern scheitert dann)
            "own-yt" => {
                app.yt_logged_in.store(true, std::sync::atomic::Ordering::Relaxed);
                app.yt_playlists.lock().unwrap().push((arg.to_string(), "Test".into()));
                app.open(nav::PageKind::Yt(youtube::YtPage::Collection { kind: "playlist".into(), id: arg.into(), title: String::new(), art: None }));
            }
            "playlists-demo" => playlist_menu::demo(&app),
            "playlist" => app.open(nav::PageKind::Playlist(arg.to_string())),
            // add-to=Playlist,Video: YouTube-Song in eine Wavely-Playlist; remote-added: als wäre er bei YouTube/Spotify hinzugefügt
            "add-to" | "remote-added" => {
                if let Some((id, video)) = arg.split_once(',') {
                    let track = Track { source: "youtube".into(), id: video.into(), title: format!("Test {video}"), ..Default::default() };
                    if name == "add-to" { app.playlist_add(id, vec![track]) } else { app.remote_added(id.into(), track) }
                }
            }
            "queue-list" => {
                let s = app.state.lock().unwrap();
                let titles: Vec<&str> = s.queue.iter().map(|t| t.title.as_str()).collect();
                eprintln!("[test] Warteschlange, läuft {:?}, Vorschläge ab {:?}: {titles:?}", s.index, s.auto_from);
            }
            "ytdebug" => {
                let a = app.clone();
                app.rt.spawn(async move {
                    let lib = services::ytm::ytm_library(&a.ytm).await;
                    eprintln!("[test] Bibliothek: {:?}", lib.as_ref().map(|l| (l.playlists.len(), l.albums.len())));
                    let liked = services::ytm::ytm_liked_ids(&a.ytm).await;
                    eprintln!("[test] Likes: {:?}", liked.as_ref().map(|l| l.len()));
                    let acc = services::ytm::ytm_account(&a.ytm).await;
                    eprintln!("[test] Konto: {:?}", acc.as_ref().map(|a| a.name.clone()));
                    eprintln!("[test] Cookie: {}", a.ytm.rp.user_auth_cookie_header().is_some());
                    eprintln!("[test] Prüfung: {:?}", a.ytm.rp.user_auth_check_cookie().await);
                    for id in ["FEmusic_liked_playlists", "FEmusic_library_landing"] {
                        let raw = a
                            .ytm
                            .rp
                            .query()
                            .authenticated()
                            .raw(rustypipe::client::ClientType::DesktopMusic, "browse", &serde_json::json!({ "browseId": id }))
                            .await;
                        match raw {
                            Ok(body) => {
                                let li = body.split("\"logged_in\",\"value\":\"").nth(1).map(|s| &s[..1]).unwrap_or("?");
                                let _ = std::fs::write(std::env::temp_dir().join(format!("wavely-{id}.json")), &body);
                                eprintln!("[test] {id}: logged_in={li}, {} Bytes", body.len());
                            }
                            Err(e) => eprintln!("[test] {id}: {e}"),
                        }
                    }
                });
            }
            "tab" => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.global::<SettingsTabs>().invoke_select(arg.into());
                }
            }
            // scroll=600: Seite um 600 px nach unten scrollen; scroll=? gibt die Position aus
            "scroll" => {
                if let Some(ui) = app.ui.upgrade() {
                    match arg.parse::<f32>() {
                        Ok(y) => ui.global::<Page>().set_scroll_y(-y),
                        Err(_) => eprintln!("[test] scroll = {}", -ui.global::<Page>().get_scroll_y()),
                    }
                }
            }
            "feedback" => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.global::<Feedback>().set_open(true);
                }
            }
            "together" => app.open_together_menu(900.0, 560.0),
            // Zusammen hören ohne Klicks (zusammen mit WAVELY_TEST_ROOM / WAVELY_TEST_ID_TOKEN / WAVELY_RTDB_URL)
            "together-start" => app.together_start(),
            "together-join" => app.together_join(arg.to_string()),
            "together-remote" => app.together_join_as(arg.to_string(), together::Mode::Remote),
            "together-perm" => app.together_set_perm(arg),
            "together-mode" => app.together_set_mode(together::Mode::parse(arg)),
            "together-leave" => app.together_leave(),
            "together-log" => app.together_log(arg),
            "toggle" => app.toggle_play(),
            "next" => app.next(),
            "seek" => {
                if let Ok(s) = arg.parse::<f64>() {
                    app.seek(s);
                }
            }
            // play-yt=ID,ID: diese YouTube-Videos als Warteschlange abspielen; add-yt=ID: anhängen
            "play-yt" | "add-yt" => {
                let tracks: Vec<Track> = arg
                    .split(',')
                    .filter(|id| !id.trim().is_empty())
                    .map(|id| Track { source: "youtube".into(), id: id.trim().into(), title: format!("Test {}", id.trim()), duration: 0.0, ..Default::default() })
                    .collect();
                if name == "play-yt" {
                    app.play_list(tracks, 0);
                } else if let Some(t) = tracks.into_iter().next() {
                    app.add_to_queue(t);
                }
            }
            // Große Ansicht des laufenden Songs auf/zu
            "expand" => app.toggle_expanded(),
            "more" => app.open_more_menu(1300.0, 900.0),
            "update-notice" => {
                if let Some(ui) = app.ui.upgrade() {
                    let n = ui.global::<UpdateNotice>();
                    n.set_version("9.9.9".into());
                    n.set_notes("- Erster Punkt der Neuerungen mit etwas längerem Text, damit er sauber umbricht und nichts überlappt\n- Zweiter Punkt".into());
                    n.set_open(true);
                }
            }
            #[cfg(windows)]
            "mini" => app.open_mini_player(),
            #[cfg(windows)]
            "mini-close" => win::mini::close_player(),
            // Fenster an eine Bildschirmstelle setzen (Taskleisten-Test mit zwei Bildschirmen)
            "pos" if nums.len() == 2 => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.window().set_position(slint::PhysicalPosition::new(nums[0] as i32, nums[1] as i32));
                }
            }
            // Fenstergröße (für Bilder langer Seiten)
            "size" if nums.len() == 2 => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.window().set_size(slint::LogicalSize::new(nums[0] as f32, nums[1] as f32));
                }
            }
            "panel" => app.toggle_panel(arg),
            // Abschlussbild der Story als PNG speichern (wie „Bild speichern“, ohne Dateiauswahl)
            "storycard" => match app.story_card_image() {
                Some(img) => {
                    let _ = img.save(arg);
                }
                None => eprintln!("[test] kein Abschlussbild"),
            },
            // Wiedergabe-Zustand ausgeben
            "state" => {
                let s = app.state.lock().unwrap();
                let title = s.current().map(|t| t.title.clone()).unwrap_or_default();
                eprintln!("[test] Song „{title}“ ({} in der Warteschlange), spielt={}, lädt={}, bei {:.0} s, Fehler: {:?}", s.queue.len(), s.playing, s.loading, s.position, s.error);
            }
            // Taste drücken (z. B. key=right, key=esc)
            "key" => {
                app.key_pressed(if arg == "esc" { "\u{1b}" } else { arg }, false, false);
            }
            // Ziehen nachstellen: dragstart=page,5 | dragmove=600,400 | dragdrop | files=2,600,400 | filesdrop=Pfad
            "dragstart" if !nums.is_empty() => {
                if let Some(ui) = app.ui.upgrade() {
                    let source = arg.split(',').next().unwrap_or("page");
                    let title = match source {
                        "queue" => app.state.lock().unwrap().queue.get(nums[0]).map(|t| t.title.clone()),
                        _ => app.page_track(nums[0]).map(|(t, _)| t.title),
                    };
                    ui.global::<Drag>().invoke_begin(source.into(), nums[0] as i32, title.unwrap_or_default().into(), "".into(), Default::default(), false);
                }
            }
            "dragmove" if nums.len() == 2 => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.global::<Drag>().invoke_move_to(nums[0] as f32, nums[1] as f32);
                }
            }
            "dragdrop" => {
                if let Some(ui) = app.ui.upgrade() {
                    ui.global::<Drag>().invoke_finish();
                }
            }
            "files" if nums.len() == 3 => {
                if let Some(ui) = app.ui.upgrade() {
                    let d = ui.global::<Drag>();
                    d.set_file_count(nums[0] as i32);
                    d.set_x(nums[1] as f32);
                    d.set_y(nums[2] as f32);
                    d.set_files(true);
                }
            }
            "filesdrop" => {
                if let Some(ui) = app.ui.upgrade() {
                    let d = ui.global::<Drag>();
                    let (target, at) = (d.get_target().to_string(), d.get_at());
                    d.set_files(false);
                    eprintln!("[test] Dateien abgelegt auf {target:?} ({at})");
                    app.files_dropped(arg.split(';').map(std::path::PathBuf::from).collect(), target, at);
                }
            }
            "queue" => eprintln!(
                "[test] Warteschlange: {:?}",
                app.state.lock().unwrap().queue.iter().map(|t| t.title.clone()).collect::<Vec<_>>()
            ),
            "playlist" if !nums.is_empty() => {
                let id = app.playlists.lock().unwrap().list.get(nums[0]).map(|p| p.id.clone());
                if let Some(id) = id {
                    app.open(nav::PageKind::Playlist(id));
                }
            }
            // auto=top-month: automatische Playlist öffnen
            "auto" => {
                if let Some(auto) = auto_playlists::find(arg) {
                    app.open(nav::PageKind::Auto(auto.id));
                }
            }
            "playlists" => {
                for p in &app.playlists.lock().unwrap().list {
                    eprintln!("[test] Playlist {}: {:?}", p.name, p.items.iter().map(|i| i.track.title.clone()).collect::<Vec<_>>());
                }
            }
            // Songs der Seite in angezeigter Reihenfolge
            "tracks" => eprintln!(
                "[test] Songs der Seite: {:?}",
                app.page.lock().unwrap().tracks.iter().map(|t| t.title.clone()).collect::<Vec<_>>()
            ),
            "dump" => {
                for (i, r) in app.page.lock().unwrap().rows.iter().enumerate() {
                    eprintln!("[test] Zeile {i}: {} {:?} ({} Kacheln)", r.kind, r.text, r.cards.len());
                }
            }
            _ => eprintln!("[test] Unbekannter Schritt: {step}"),
        }
        next(app, queue);
    }
    queue.retain(|s| !s.is_empty());
    next(app, queue);
}

/// "#ff4f7b" → Farbe
pub fn parse_hex(hex: &str) -> Option<slint::Color> {
    let hex = hex.trim_start_matches('#');
    if hex.len() != 6 {
        return None;
    }
    let n = u32::from_str_radix(hex, 16).ok()?;
    Some(slint::Color::from_rgb_u8((n >> 16) as u8, (n >> 8) as u8, n as u8))
}

/// Verlauf laden; beim ersten Start aus der Hörstatistik der bisherigen Wavely aufbauen
fn load_history(store: &store::Store) -> Vec<store::HistoryEntry> {
    let history = store.history();
    if !history.is_empty() {
        return history;
    }
    let mut plays = store.load_plays(0);
    plays.sort_by_key(|p| std::cmp::Reverse(p["t"].as_u64().unwrap_or(0)));
    let history: Vec<store::HistoryEntry> = plays
        .into_iter()
        .take(store::MAX_HISTORY)
        .map(|p| store::HistoryEntry {
            played_at: p["t"].as_u64().unwrap_or(0),
            track: Track {
                source: p["src"].as_str().unwrap_or("youtube").into(),
                id: p["id"].as_str().map(str::to_string).unwrap_or_else(|| p["id"].to_string()),
                title: p["title"].as_str().unwrap_or("").into(),
                artist: p["artist"].as_str().map(str::to_string),
                album: p["album"].as_str().map(str::to_string),
                artwork_url: p["art"].as_str().map(str::to_string),
                duration: p["d"].as_f64().unwrap_or(0.0),
                ..Default::default()
            },
        })
        .collect();
    store.save_history(&history);
    history
}
