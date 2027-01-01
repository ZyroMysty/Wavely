//! „Zu Playlist hinzufügen“: eine Auswahl mit allen Playlists, in die man schreiben kann –
//! Wavely, YouTube Music und Spotify, nach Dienst gruppiert. Player-Leiste, Rechtsklick-Menü und
//! Mini-Player zeigen dieselben Einträge. Kommt der Song aus einer anderen Quelle, wird er beim
//! Zieldienst herausgesucht. (SoundCloud: Wavely kann dort nur lesen.)

use std::{
    sync::{atomic::Ordering, Arc},
    time::{Duration, Instant},
};

use crate::{
    nav::PageKind,
    player::{PlaylistAdd, Track},
    services::{spotify, ytm},
    spotify_view::SpPage,
    youtube::YtPage,
    App,
};

/// So alt dürfen die Listen von YouTube und Spotify beim Öffnen sein, ohne neu zu laden
const MAX_AGE: Duration = Duration::from_secs(3 * 60);

#[derive(Clone, Debug, PartialEq)]
pub enum Entry {
    /// Überschrift eines Dienstes
    Heading(&'static str),
    /// Neue Playlist anlegen (Kennung)
    New(&'static str),
    Playlist {
        id: String,
        name: String,
        /// Song ist schon drin (nur bei Wavely-Playlists bekannt)
        has: bool,
    },
}

/// Ein Dienst mit seinen Playlists (ID, Name, Song ist schon drin)
struct Section {
    title: &'static str,
    new: &'static str,
    prefix: &'static str,
    playlists: Vec<(String, String, bool)>,
}

/// Einträge in Anzeigereihenfolge. Nur ein Dienst: ohne Überschrift, die würde nichts erklären.
fn entries(sections: Vec<Section>) -> Vec<Entry> {
    let headings = sections.len() > 1;
    let mut list = Vec::new();
    for s in sections {
        if headings {
            list.push(Entry::Heading(s.title));
        }
        list.push(Entry::New(s.new));
        list.extend(s.playlists.into_iter().map(|(id, name, has)| Entry::Playlist { id: format!("{}{id}", s.prefix), name, has }));
    }
    list
}

impl App {
    pub fn playlist_entries(&self, track: &Track) -> Vec<Entry> {
        let (youtube_on, spotify_on) = {
            let s = self.settings.lock().unwrap();
            (s.module_on("youtube"), s.module_on("spotify"))
        };
        let remote = |list: &[(String, String)]| list.iter().map(|(id, name)| (id.clone(), name.clone(), false)).collect();
        let mut sections = vec![Section {
            title: "Wavely",
            new: "new-playlist",
            prefix: "add:",
            playlists: self
                .playlists
                .lock()
                .unwrap()
                .list
                .iter()
                .map(|p| (p.id.clone(), p.name.clone(), p.items.iter().any(|i| crate::dedupe::same_entry(&i.track, track))))
                .collect(),
        }];
        if youtube_on && self.yt_logged_in.load(Ordering::Relaxed) {
            sections.push(Section { title: "YouTube Music", new: "yt-new", prefix: "yt-add:", playlists: remote(&self.yt_playlists.lock().unwrap()) });
        }
        if spotify_on && self.spotify_logged_in() {
            sections.push(Section { title: "Spotify", new: "sp-new", prefix: "sp-add:", playlists: remote(&self.sp_playlists.lock().unwrap()) });
        }
        entries(sections)
    }

    /// Playlists von YouTube und Spotify im Hintergrund auffrischen (höchstens alle paar Minuten).
    /// Das offene Menü zeigt die neuen Einträge, sobald sie da sind.
    pub fn refresh_remote_playlists(self: &Arc<Self>) {
        {
            let mut at = self.remote_playlists_at.lock().unwrap();
            if at.is_some_and(|t| t.elapsed() < MAX_AGE) {
                return;
            }
            *at = Some(Instant::now());
        }
        let app = self.clone();
        self.rt.spawn(async move {
            let youtube = async {
                if !app.yt_logged_in.load(Ordering::Relaxed) {
                    return false;
                }
                let Ok(library) = ytm::ytm_library(&app.ytm).await else { return false };
                let list = library.playlists.into_iter().filter(|p| p.editable).map(|p| (p.id, p.title)).collect();
                replace(&app.yt_playlists, list)
            };
            let spotify = async {
                if !app.spotify_logged_in() {
                    return false;
                }
                let Ok(list) = spotify::spotify_own_playlists(&app.spotify).await else { return false };
                replace(&app.sp_playlists, list)
            };
            let (a, b) = tokio::join!(youtube, spotify);
            if a || b {
                let app = app.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    app.update_playlist_menu();
                    app.update_remote_order();
                });
            }
        });
    }

    /// Eintrag der Auswahl ausführen
    pub fn playlist_pick(self: &Arc<Self>, id: &str, track: Track) {
        match id {
            "new-playlist" => {
                *self.dialog_tracks.lock().unwrap() = vec![track];
                self.ask_playlist_name(None);
            }
            "yt-new" => self.ask_remote_playlist_name("youtube-new", "Neue YouTube-Playlist (privat)", track),
            "sp-new" => self.ask_remote_playlist_name("spotify-new", "Neue Spotify-Playlist (privat)", track),
            _ => {
                if let Some(pid) = id.strip_prefix("yt-add:") {
                    self.youtube_playlist_add(pid.to_string(), track);
                } else if let Some(pid) = id.strip_prefix("sp-add:") {
                    self.spotify_playlist_add(pid.to_string(), track);
                } else if let Some(pid) = id.strip_prefix("add:") {
                    self.playlist_add(pid, vec![track]);
                }
            }
        }
    }

    fn ask_remote_playlist_name(self: &Arc<Self>, target: &str, title: &'static str, track: Track) {
        *self.dialog_tracks.lock().unwrap() = vec![track];
        *self.dialog_target.lock().unwrap() = Some(target.into());
        self.ui(move |ui| {
            use slint::ComponentHandle;
            let d = ui.global::<crate::Dialog>();
            d.set_title(title.into());
            d.set_value("Neue Playlist".into());
            d.set_confirm_text("Erstellen".into());
            d.set_open(true);
        });
    }

    fn youtube_playlist_add(self: &Arc<Self>, pid: String, track: Track) {
        let title = name_of(&self.yt_playlists.lock().unwrap(), &pid);
        let app = self.clone();
        self.rt.spawn(async move {
            let result = async {
                let video = app.youtube_id(&track).await?;
                app.with_yt_login(|| ytm::ytm_add_to_playlist(&app.ytm, pid.clone(), vec![video.clone()])).await
            };
            match result.await {
                Ok(()) => {
                    app.toast(&format!("Zu „{title}“ hinzugefügt"), false);
                    app.remote_added(pid, track);
                }
                Err(e) => app.toast_problem("playlist", &format!("Der Song konnte nicht zu „{title}“ hinzugefügt werden"), &e),
            }
        });
    }

    /// Zu einer Playlist bei YouTube oder Spotify hinzugefügt: Läuft sie gerade, kommt der Song auch
    /// in die Warteschlange
    pub fn remote_added(self: &Arc<Self>, pid: String, track: Track) {
        let app = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            app.queue_follow(|page| match page {
                PageKind::Yt(YtPage::Collection { kind, id, .. }) | PageKind::Sp(SpPage::Collection { kind, id, .. }) if kind == "playlist" && *id == pid => {
                    vec![PlaylistAdd { track, prev: None, last: true }]
                }
                _ => Vec::new(),
            });
        });
    }

    /// ID der offenen Seite, wenn sie eine eigene YouTube-Playlist ist (nur die darf man ändern)
    pub fn own_youtube_playlist(&self) -> Option<String> {
        let Some(PageKind::Yt(YtPage::Collection { kind, id, .. })) = self.current_page() else { return None };
        let own = kind == "playlist"
            && self.yt_logged_in.load(Ordering::Relaxed)
            && self.yt_playlists.lock().unwrap().iter().any(|(i, _)| *i == id);
        own.then_some(id)
    }

    pub fn youtube_playlist_remove(self: &Arc<Self>, pid: String, track: Track) {
        let title = name_of(&self.yt_playlists.lock().unwrap(), &pid);
        let key = self.page_key();
        let app = self.clone();
        self.rt.spawn(async move {
            match app.with_yt_login(|| ytm::ytm_remove_from_playlist(&app.ytm, &pid, &track.id)).await {
                Ok(()) => {
                    app.toast(&format!("Aus „{title}“ entfernt"), false);
                    let _ = slint::invoke_from_event_loop(move || app.change_page(&key, |page| page.remove_track(&track.id)));
                }
                Err(e) => app.toast_problem("playlist", &format!("Der Song konnte nicht aus „{title}“ entfernt werden"), &e),
            }
        });
    }

    /// Eigene YouTube-Playlist offen: Songs lassen sich darin per Ziehen umordnen
    pub fn update_remote_order(self: &Arc<Self>) {
        let on = self.own_youtube_playlist().is_some();
        self.ui(move |ui| {
            use slint::ComponentHandle;
            ui.global::<crate::Page>().set_remote_order(on);
        });
    }

    /// Song der offenen YouTube-Playlist an die Lücke `gap` ziehen: gleich zeigen, dann bei YouTube ändern
    pub fn youtube_playlist_move(self: &Arc<Self>, pid: String, from: usize, gap: usize) {
        let old = self.page.lock().unwrap().tracks.clone();
        let to = if gap > from { gap - 1 } else { gap };
        if from >= old.len() || to >= old.len() || to == from {
            return;
        }
        let ids = |tracks: &[Track]| tracks.iter().map(|t| t.id.clone()).collect::<Vec<_>>();
        let mut new = old.clone();
        let track = new.remove(from);
        new.insert(to, track);
        let (before, after) = (ids(&old), ids(&new));
        let title = name_of(&self.yt_playlists.lock().unwrap(), &pid);
        let key = self.page_key();
        self.change_page(&key, |page| page.tracks = new);
        let app = self.clone();
        self.rt.spawn(async move {
            let Err(e) = app.with_yt_login(|| ytm::ytm_move_in_playlist(&app.ytm, &pid, &before, from, to)).await else { return };
            app.toast_problem("playlist", &format!("Die Reihenfolge von „{title}“ konnte nicht geändert werden"), &e);
            let _ = slint::invoke_from_event_loop(move || {
                app.change_page(&key, |page| {
                    if ids(&page.tracks) == after {
                        page.tracks = old;
                    }
                });
            });
        });
    }

    fn spotify_playlist_add(self: &Arc<Self>, pid: String, track: Track) {
        let title = name_of(&self.sp_playlists.lock().unwrap(), &pid);
        let app = self.clone();
        self.rt.spawn(async move {
            let result = async {
                let Some(id) = app.spotify_id(&track).await? else { return Ok::<_, String>(None) };
                // Spotify nimmt denselben Song auch mehrmals an
                let songs = spotify::spotify_collection(&app.spotify, "playlist".into(), pid.clone()).await?;
                if songs.tracks.iter().any(|t| t.id == id) {
                    return Ok(Some(false));
                }
                spotify::spotify_add_to_playlist(&app.spotify, &pid, &[id]).await?;
                Ok(Some(true))
            };
            match result.await {
                Ok(Some(true)) => {
                    app.toast(&format!("Zu „{title}“ hinzugefügt"), false);
                    app.remote_added(pid, track);
                }
                Ok(Some(false)) => app.toast(&format!("Der Song ist schon in „{title}“"), false),
                Ok(None) => app.toast(&format!("„{}“ gibt es bei Spotify nicht", track.title), true),
                Err(e) => app.spotify_playlist_problem(&format!("Der Song konnte nicht zu „{title}“ hinzugefügt werden"), &e),
            }
        });
    }

    /// Name im Dialog bestätigt: Playlist bei YouTube bzw. Spotify anlegen
    pub fn remote_playlist_create(self: &Arc<Self>, target: &str, name: String, tracks: Vec<Track>) {
        let spotify = target == "spotify-new";
        let app = self.clone();
        self.rt.spawn(async move {
            let result = async {
                let mut ids = Vec::new();
                for track in &tracks {
                    if spotify {
                        ids.extend(app.spotify_id(track).await?);
                    } else {
                        ids.push(app.youtube_id(track).await?);
                    }
                }
                let missing = ids.len() < tracks.len();
                let id = if spotify {
                    spotify::spotify_create_playlist(&app.spotify, name.clone(), None, false, ids).await?.id
                } else {
                    app.with_yt_login(|| ytm::ytm_create_playlist(&app.ytm, name.clone(), "PRIVATE".into(), ids.clone())).await?
                };
                Ok::<_, String>((id, missing))
            };
            match result.await {
                Ok((id, missing)) => {
                    let list = if spotify { &app.sp_playlists } else { &app.yt_playlists };
                    list.lock().unwrap().insert(0, (id, name.clone()));
                    let service = if spotify { "Spotify" } else { "YouTube" };
                    if missing {
                        app.toast(&format!("{service}-Playlist „{name}“ erstellt – den Song gibt es dort aber nicht"), true);
                    } else {
                        app.toast(&format!("{service}-Playlist „{name}“ erstellt"), false);
                    }
                }
                Err(e) if spotify => app.spotify_playlist_problem(&format!("Die Playlist „{name}“ konnte nicht erstellt werden"), &e),
                Err(e) => app.toast_problem("playlist", &format!("Die Playlist „{name}“ konnte nicht erstellt werden"), &e),
            }
        });
    }

    /// Video zum Song; aus anderen Quellen wird er bei YouTube Music gesucht
    async fn youtube_id(self: &Arc<Self>, track: &Track) -> Result<String, String> {
        if track.source != "youtube" {
            self.toast("Song wird bei YouTube Music gesucht…", false);
        }
        self.resolve_video(track).await
    }

    /// Spotify-ID zum Song; aus anderen Quellen wird er bei Spotify gesucht (`None`: nicht gefunden)
    async fn spotify_id(self: &Arc<Self>, track: &Track) -> Result<Option<String>, String> {
        if track.source == "spotify" {
            return Ok(Some(track.id.clone()));
        }
        self.toast("Song wird bei Spotify gesucht…", false);
        let found = spotify::spotify_match(&self.spotify, track.title.clone(), track.artist.clone(), track.duration).await?;
        Ok(found.map(|t| t.id))
    }

    /// Ältere Spotify-Anmeldungen dürfen Playlists nur lesen: dann neu anmelden anbieten
    fn spotify_playlist_problem(self: &Arc<Self>, what: &str, detail: &str) {
        if detail == "SCOPE" {
            let app = self.clone();
            self.toast_action("Wavely darf deine Spotify-Playlists noch nicht ändern.", "Neu anmelden", move || {
                app.service_action("spotify-login");
            });
        } else {
            self.toast_problem("playlist", what, detail);
        }
    }
}

/// Liste ersetzen; `true`, wenn sich etwas geändert hat
fn replace(target: &std::sync::Mutex<Vec<(String, String)>>, list: Vec<(String, String)>) -> bool {
    let mut current = target.lock().unwrap();
    let changed = *current != list;
    *current = list;
    changed
}

fn name_of(list: &[(String, String)], id: &str) -> String {
    list.iter().find(|(i, _)| i == id).map(|(_, name)| name.clone()).unwrap_or_default()
}

/// Test-Hilfe: lange Listen von YouTube und Spotify ohne Anmeldung (nur mit Wegwerf-Profil)
pub fn demo(app: &Arc<App>) {
    app.yt_logged_in.store(true, Ordering::Relaxed);
    let _ = std::fs::create_dir_all(&app.spotify.dir);
    let _ = std::fs::write(app.spotify.dir.join("token.json"), "{}");
    *app.remote_playlists_at.lock().unwrap() = Some(Instant::now());
    let names = ["Chillen", "Workout", "Autofahrt", "Lernen und Konzentrieren mit ganz langem Namen", "Party", "Sommer 2026", "Deutschrap", "Schlafen"];
    let list = |prefix: &str| names.iter().enumerate().map(|(i, n)| (format!("{prefix}{i}"), n.to_string())).collect::<Vec<_>>();
    *app.yt_playlists.lock().unwrap() = list("yt");
    *app.sp_playlists.lock().unwrap() = list("sp");
}

#[cfg(test)]
mod tests {
    use super::*;

    fn section(title: &'static str, prefix: &'static str, ids: &[&str]) -> Section {
        Section { title, new: "new", prefix, playlists: ids.iter().map(|i| (i.to_string(), i.to_uppercase(), false)).collect() }
    }

    #[test]
    fn headings_only_with_several_services() {
        let one = entries(vec![section("Wavely", "add:", &["a"])]);
        assert_eq!(one, vec![Entry::New("new"), Entry::Playlist { id: "add:a".into(), name: "A".into(), has: false }]);
        let two = entries(vec![section("Wavely", "add:", &[]), section("YouTube Music", "yt-add:", &["b"])]);
        assert_eq!(two[0], Entry::Heading("Wavely"));
        assert_eq!(two[2], Entry::Heading("YouTube Music"));
        assert_eq!(two[4], Entry::Playlist { id: "yt-add:b".into(), name: "B".into(), has: false });
    }

    #[test]
    fn replace_reports_changes() {
        let list = std::sync::Mutex::new(Vec::new());
        let new = vec![("1".to_string(), "A".to_string())];
        assert!(replace(&list, new.clone()));
        assert!(!replace(&list, new.clone()));
        assert_eq!(name_of(&new, "1"), "A");
    }
}
