//! Eigene Wavely-Seiten: Startseite und Wavely-Playlists (wie HomeView.svelte, PlaylistView.svelte).

use std::{
    collections::HashMap,
    sync::{atomic::Ordering, Arc},
};

use slint::{ComponentHandle, ModelRc, VecModel};

use crate::{
    icon,
    nav::PageKind,
    pages::{CardData, PageData, Target},
    player::{PlaylistAdd, Track},
    services::ytm,
    App, Dialog, Nav, NavItem,
};

fn greeting() -> &'static str {
    let hour = host_hour();
    match hour {
        0..=4 => "Gute Nacht",
        5..=10 => "Guten Morgen",
        11..=17 => "Guten Tag",
        _ => "Guten Abend",
    }
}

/// Aktuelle Stunde in Ortszeit
fn host_hour() -> u32 {
    #[cfg(windows)]
    {
        let time = unsafe { windows::Win32::System::SystemInformation::GetLocalTime() };
        time.wHour as u32
    }
    #[cfg(not(windows))]
    {
        12
    }
}

/// Heutiges Datum in Ortszeit: (Jahr, Monat, Tag)
pub fn local_date() -> (u16, u16, u16) {
    #[cfg(windows)]
    {
        let time = unsafe { windows::Win32::System::SystemInformation::GetLocalTime() };
        (time.wYear, time.wMonth, time.wDay)
    }
    #[cfg(not(windows))]
    {
        let days = crate::store::now_ms() / 86_400_000;
        // Tage seit 1970 → Datum (UTC, „civil from days“)
        let z = days as i64 + 719_468;
        let era = z.div_euclid(146_097);
        let doe = z - era * 146_097;
        let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        let mp = (5 * doy + 2) / 153;
        let d = doy - (153 * mp + 2) / 5 + 1;
        let m = if mp < 10 { mp + 3 } else { mp - 9 };
        let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
        (y as u16, m as u16, d as u16)
    }
}

/// Uhrzeit „HH:MM“ in Ortszeit
pub fn clock_time() -> String {
    #[cfg(windows)]
    {
        let time = unsafe { windows::Win32::System::SystemInformation::GetLocalTime() };
        format!("{:02}:{:02}", time.wHour, time.wMinute)
    }
    #[cfg(not(windows))]
    {
        String::new()
    }
}

pub(crate) fn key_of(t: &Track) -> String {
    format!("{}:{}", t.source, t.id)
}

pub(crate) fn first_artist(t: &Track) -> String {
    t.artists
        .first()
        .map(|a| a.name.clone())
        .unwrap_or_else(|| t.artist.clone().unwrap_or_default().split(',').next().unwrap_or("").trim().to_string())
}

/// Cover-Bild einer Wavely-Playlist: erstes Cover ihrer Songs
fn playlist_art(p: &crate::playlists::Playlist) -> Option<String> {
    p.items.iter().find_map(|i| i.track.artwork_url.clone())
}

pub fn playlist_card(p: &crate::playlists::Playlist) -> CardData {
    let n = p.items.len();
    let kind = if p.shared.is_some() { "Gemeinsam" } else { "Wavely" };
    CardData {
        title: p.name.clone(),
        subtitle: format!("{kind} · {n} {}", if n == 1 { "Song" } else { "Songs" }),
        art: playlist_art(p),
        round: false,
        target: Target::Playlist(p.id.clone()),
    }
}

pub fn home_page(app: &Arc<App>) -> PageData {
    let mut p = PageData::default();
    p.title(greeting());
    let history = app.history.lock().unwrap().clone();

    // Stimmungs-Knöpfe und „Weiterhören“ (Playlists, Alben, Radios und Songs mit Stelle)
    crate::home::top_sections(app, &mut p);
    // Punkte für neu entdeckte Songs (Woche, Monat, insgesamt)
    crate::points::home_section(app, &mut p);
    if history.is_empty() {
        p.message("Hier erscheinen bald deine zuletzt gehörten Songs, deine Lieblingssongs und Mixes, die zu dir passen.");
    }
    // Tagesmixe und „Neu von deinen Künstlern“ (gespeichert, im Hintergrund erneuert)
    crate::home::more_sections(app, &mut p);
    // Automatische Playlists (Top 50, Entdeckt diese Woche, Lange nicht gehört)
    crate::auto_playlists::home_section(app, &mut p);

    // Letzte 30 Tage: Top-Künstler (Mix) und Top-Songs
    let since = crate::store::now_ms().saturating_sub(30 * 24 * 60 * 60 * 1000);
    let mut artists: HashMap<String, (String, usize, Track)> = HashMap::new();
    let mut songs: HashMap<String, (Track, usize)> = HashMap::new();
    for e in history.iter().filter(|e| e.played_at >= since) {
        let name = first_artist(&e.track);
        if !name.is_empty() {
            let entry = artists.entry(name.to_lowercase()).or_insert((name, 0, e.track.clone()));
            entry.1 += 1;
            // Bevorzugt einen YouTube-Song als Startpunkt (Mix kommt von YouTube Music)
            if entry.2.source != "youtube" && e.track.source == "youtube" {
                entry.2 = e.track.clone();
            }
        }
        songs.entry(key_of(&e.track)).or_insert((e.track.clone(), 0)).1 += 1;
    }
    let mut artists: Vec<_> = artists.into_values().collect();
    artists.sort_by(|a, b| b.1.cmp(&a.1));
    if !artists.is_empty() {
        p.heading("Mixes für dich");
        let mut mixes = Vec::new();
        for (name, plays, seed) in artists.into_iter().take(6) {
            let index = p.tracks.len();
            mixes.push(CardData {
                title: format!("{name} Mix"),
                subtitle: format!("{plays}× gehört"),
                art: seed.artwork_url.clone(),
                round: false,
                target: Target::Action(format!("mix:{index}")),
            });
            p.tracks.push(seed);
        }
        p.cards(mixes);
    }
    let mut songs: Vec<_> = songs.into_values().collect();
    songs.sort_by(|a, b| b.1.cmp(&a.1));
    if songs.len() >= 3 {
        p.heading("Deine Top-Songs · letzte 30 Tage");
        p.tracks(songs.into_iter().take(10).map(|(t, _)| t));
    }

    let playlists: Vec<CardData> = app.playlists.lock().unwrap().list.iter().take(12).map(playlist_card).collect();
    if !playlists.is_empty() {
        p.heading("Deine Playlists");
        p.cards(playlists);
    }

    // Charts von YouTube Music (im Hintergrund geladen)
    match app.charts.lock().unwrap().as_ref() {
        Some(charts) => {
            if !charts.top_tracks.is_empty() {
                p.heading("Charts Deutschland");
                p.tracks(charts.top_tracks.iter().cloned().map(Track::from));
            }
            if !charts.new_albums.is_empty() {
                p.heading("Neuerscheinungen");
                p.cards(
                    charts
                        .new_albums
                        .iter()
                        .map(|c| CardData {
                            title: c.title.clone(),
                            subtitle: c.subtitle.clone().unwrap_or_default(),
                            art: c.artwork_url.clone(),
                            round: false,
                            target: Target::Collection { kind: c.kind.clone(), id: c.id.clone(), title: c.title.clone(), art: c.artwork_url.clone() },
                        })
                        .collect(),
                );
            }
            if !charts.top_artists.is_empty() {
                p.heading("Angesagte Künstler");
                p.cards(
                    charts
                        .top_artists
                        .iter()
                        .map(|a| CardData {
                            title: a.name.clone(),
                            subtitle: "Künstler".into(),
                            art: a.image_url.clone(),
                            round: true,
                            target: Target::Artist { id: a.id.clone(), name: a.name.clone() },
                        })
                        .collect(),
                );
            }
        }
        None => {
            p.message("Charts werden geladen…");
            load_charts(app);
        }
    }
    p.spacer();
    p
}

/// Charts höchstens einmal pro Start laden
fn load_charts(app: &Arc<App>) {
    if app.charts_loading.swap(true, std::sync::atomic::Ordering::SeqCst) {
        return;
    }
    let app = app.clone();
    app.rt.clone().spawn(async move {
        if let Ok(mut home) = ytm::ytm_home(&app.ytm).await {
            if app.hide_ai() {
                home.top_tracks = ytm::hide_ai(&app.ytm, home.top_tracks).await;
                home.trending = ytm::hide_ai(&app.ytm, home.trending).await;
            }
            *app.charts.lock().unwrap() = Some(home);
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, PageKind::Home)));
        } else {
            app.charts_loading.store(false, std::sync::atomic::Ordering::SeqCst);
        }
    });
}

pub fn playlist_page(app: &Arc<App>, id: &str) -> PageData {
    let mut p = PageData::default();
    let playlists = app.playlists.lock().unwrap();
    let Some(playlist) = playlists.get(id) else {
        p.title("Playlist");
        p.message("Diese Playlist gibt es nicht mehr.");
        return p;
    };
    let n = playlist.items.len();
    let tracks: Vec<Track> = playlist.items.iter().map(|i| i.track.clone()).collect();
    let tracks = app.merge_duplicates(tracks);
    let hidden = n - tracks.len();
    let mut count = format!("{n} {}", if n == 1 { "Song" } else { "Songs" });
    if hidden > 0 {
        count += &format!(" · {hidden} doppelt ausgeblendet");
    }
    let me = playlists.me.uid.clone();
    let shared = playlist.shared.clone();
    let label = if shared.is_some() { "Gemeinsame Playlist" } else { "Wavely-Playlist" };
    p.hero(label, &playlist.name, &count, playlist_art(playlist), false);
    match &shared {
        Some(s) if !s.is_owner(&me) => p.buttons(&[
            ("play", "Abspielen", icon::PLAY),
            ("shuffle", "Zufall", icon::SHUFFLE),
            ("delete-playlist", "Verlassen", icon::LOGOUT),
        ]),
        _ => p.buttons(&[
            ("play", "Abspielen", icon::PLAY),
            ("shuffle", "Zufall", icon::SHUFFLE),
            ("rename-playlist", "Umbenennen", icon::EDIT),
            ("delete-playlist", "Löschen", icon::TRASH),
        ]),
    }
    if let Some(s) = &shared {
        crate::shared::page_controls(app, &mut p, playlist, s, &me);
        // Wer welchen Song hinzugefügt hat (in der Spalte „Album“)
        for item in &playlist.items {
            let text = crate::shared::added_by_text(item, &me);
            if !text.is_empty() {
                p.notes.insert(key_of(&item.track), text);
            }
        }
    } else if let Some(row) = crate::shared::invite_row(app, id) {
        p.rows.push(row);
    }
    if n == 0 {
        p.message("Noch leer – zieh Songs hierher oder füge sie über das Menü (Rechtsklick) hinzu.");
    } else if let Some(row) = crate::friends::share_row(app, id) {
        p.rows.push(row);
    }
    p.tracks(tracks);
    if let Some(s) = &shared {
        crate::shared::page_members(&mut p, playlist, s, &me);
    }
    p.spacer();
    p
}

/// Einträge der Seitenleiste: Playlists (gemeinsame mit Symbol) und ihre Song-Anzahl
pub fn nav_items(playlists: &crate::playlists::Playlists) -> (Vec<NavItem>, Vec<i32>) {
    playlists
        .list
        .iter()
        .map(|p| {
            let icon = if p.shared.is_some() { icon::GROUP } else { "" };
            (NavItem { id: p.id.clone().into(), label: p.name.clone().into(), icon: icon.into() }, p.items.len() as i32)
        })
        .unzip()
}

impl App {
    /// Einstellung „Doppelte zusammenfassen“: gleiche Songs nur einmal (das erste Vorkommen)
    pub fn merge_duplicates(&self, tracks: Vec<Track>) -> Vec<Track> {
        let on = {
            let s = self.settings.lock().unwrap();
            s.detect_duplicates && s.merge_duplicates
        };
        if !on {
            return tracks;
        }
        let keep = crate::dedupe::merged_indices(&tracks);
        let mut tracks: Vec<Option<Track>> = tracks.into_iter().map(Some).collect();
        keep.into_iter().filter_map(|i| tracks[i].take()).collect()
    }

    /// Playlists geändert: speichern, anzeigen und ins Wavely-Konto laden
    pub fn playlists_changed(self: &Arc<Self>) {
        self.playlists_changed_local();
        // Gemeinsame Playlists: Änderungen einzeln hochladen
        self.shared_flush();
        let Some(session) = self.account.logged_in() else { return };
        let app = self.clone();
        self.rt.spawn(async move {
            let (list, deleted) = {
                let mut p = app.playlists.lock().unwrap();
                (p.list.clone(), std::mem::take(&mut p.deleted))
            };
            if app.account.push_playlists(&session.uid, &list, &deleted).await.is_err() {
                // Beim nächsten Abgleich nochmal versuchen
                app.playlists.lock().unwrap().deleted.extend(deleted);
            }
        });
    }

    /// Playlists in der Seitenleiste anzeigen und speichern (ohne Hochladen)
    pub fn playlists_changed_local(self: &Arc<Self>) {
        let ((items, counts), added): ((Vec<NavItem>, Vec<i32>), _) = {
            let mut playlists = self.playlists.lock().unwrap();
            playlists.save(&self.store);
            (nav_items(&playlists), std::mem::take(&mut playlists.added))
        };
        self.queue_follow(|page| {
            let PageKind::Playlist(id) = page else { return Vec::new() };
            added.iter().filter(|(p, _)| p == id).map(|(_, a)| a.clone()).collect()
        });
        self.ui(move |ui| {
            let nav = ui.global::<Nav>();
            nav.set_playlists(ModelRc::from(std::rc::Rc::new(VecModel::from(items))));
            nav.set_playlist_counts(ModelRc::from(std::rc::Rc::new(VecModel::from(counts))));
        });
    }

    /// Neue Songs der Playlist, aus der gerade gespielt wird, in die Warteschlange einreihen.
    /// `added` liefert sie zur laufenden Seite.
    pub fn queue_follow(self: &Arc<Self>, added: impl FnOnce(&PageKind) -> Vec<PlaylistAdd>) {
        // Im Raum als Mitglied und in der Rückblick-Story steht hier eine andere Warteschlange
        if self.together_member().is_some() || self.story.music_active.load(Ordering::SeqCst) {
            return;
        }
        let Some(page) = self.home.context.lock().unwrap().as_deref().and_then(PageKind::from_key) else { return };
        let added = added(&page);
        let changed = {
            let mut s = self.state.lock().unwrap();
            added.iter().filter(|a| s.follow(a, |n| rand::random_range(0..n))).count() > 0
        };
        if changed {
            self.recent_follow();
            self.sync_queue();
            self.sync_player();
        }
    }

    pub fn playlist_create(self: &Arc<Self>, name: &str, tracks: Vec<Track>) -> String {
        let id = self.playlists.lock().unwrap().create(name, tracks);
        self.playlists_changed();
        id
    }

    pub fn playlist_add(self: &Arc<Self>, id: &str, tracks: Vec<Track>) {
        // Ein Song, der aus einer anderen Quelle schon drin ist: erst nachfragen
        if let [track] = tracks.as_slice() {
            if self.settings.lock().unwrap().detect_duplicates {
                let found = self.playlists.lock().unwrap().get(id).and_then(|p| {
                    let other = crate::dedupe::find_other(track, p.items.iter().map(|i| &i.track))?;
                    Some((p.name.clone(), other.clone()))
                });
                let exact = self.playlists.lock().unwrap().get(id).is_some_and(|p| p.items.iter().any(|i| crate::dedupe::same_entry(&i.track, track)));
                if let (Some((name, other)), false) = (found, exact) {
                    let message = format!(
                        "„{}“ ist schon in „{name}“ („{}“, {}).",
                        track.title,
                        other.title,
                        crate::dedupe::source_label(&other.source)
                    );
                    self.ask_duplicate(&format!("dup-add:{id}"), track.clone(), message, "Trotzdem hinzufügen");
                    return;
                }
            }
        }
        self.playlist_add_now(id, tracks);
    }

    /// Hinzufügen ohne Nachfrage (gleiche Einträge werden trotzdem übersprungen)
    pub fn playlist_add_now(self: &Arc<Self>, id: &str, tracks: Vec<Track>) {
        let (added, name) = {
            let mut playlists = self.playlists.lock().unwrap();
            let added = playlists.add(id, tracks.clone());
            (added, playlists.get(id).map(|p| p.name.clone()).unwrap_or_default())
        };
        self.playlists_changed();
        match (added, tracks.first()) {
            (0, Some(t)) => self.toast(&format!("„{}“ ist schon in „{name}“", t.title), false),
            _ => self.toast(&format!("Zu „{name}“ hinzugefügt"), false),
        }
        let pid = id.to_string();
        self.refresh_if_showing(|p| matches!(p, PageKind::Playlist(x) if *x == pid));
    }

    pub fn playlist_delete(self: &Arc<Self>, id: &str) {
        // Gemeinsame: Besitzer löscht für alle, Mitglieder verlassen sie
        if self.shared_delete(id) {
            return;
        }
        self.playlists.lock().unwrap().delete(id);
        self.playlists_changed();
        self.toast("Playlist gelöscht", false);
        self.show_view("home");
    }

    pub fn playlist_remove_item(self: &Arc<Self>, id: &str, index: usize) {
        if !self.playlists.lock().unwrap().remove_item(id, index) {
            self.toast("Hier darfst du nur deine eigenen Songs entfernen.", true);
            return;
        }
        self.playlists_changed();
        let pid = id.to_string();
        self.refresh_if_showing(|p| matches!(p, PageKind::Playlist(x) if *x == pid));
    }

    /// Namensdialog: neue Playlist (mit Songs) oder Umbenennen
    pub fn ask_playlist_name(self: &Arc<Self>, rename: Option<String>) {
        let current = rename.as_ref().and_then(|id| self.playlists.lock().unwrap().get(id).map(|p| p.name.clone()));
        *self.dialog_target.lock().unwrap() = rename.clone();
        let title = if rename.is_some() { "Playlist umbenennen" } else { "Neue Wavely-Playlist" };
        let value = current.unwrap_or_else(|| {
            self.dialog_tracks.lock().unwrap().first().map(|t| format!("Mix mit {}", t.title)).unwrap_or_else(|| "Neue Playlist".into())
        });
        let confirm = if rename.is_some() { "Speichern" } else { "Erstellen" };
        self.ui(move |ui| {
            let d = ui.global::<Dialog>();
            d.set_title(title.into());
            d.set_value(value.into());
            d.set_confirm_text(confirm.into());
            d.set_open(true);
        });
    }

    pub fn dialog_confirm(self: &Arc<Self>, value: String) {
        self.ui(|ui| {
            let d = ui.global::<Dialog>();
            d.set_open(false);
            d.set_message(Default::default());
        });
        let target = self.dialog_target.lock().unwrap().take();
        match target {
            Some(target) if target == "dup-like" => {
                let tracks = std::mem::take(&mut *self.dialog_tracks.lock().unwrap());
                if let Some(track) = tracks.into_iter().next() {
                    self.set_like(track);
                }
            }
            Some(target) if target.starts_with("dup-add:") => {
                let tracks = std::mem::take(&mut *self.dialog_tracks.lock().unwrap());
                self.playlist_add_now(&target["dup-add:".len()..], tracks);
            }
            Some(target) if target == "together" => self.together_join(value),
            Some(target) if target == "together-remote" => self.together_join_as(value, crate::together::Mode::Remote),
            Some(target) if target == "friend-add" => self.friend_add(value),
            Some(target) if target.starts_with("shared-") => self.shared_confirmed(&target),
            Some(target) if target == "youtube-new" || target == "spotify-new" => {
                let tracks = std::mem::take(&mut *self.dialog_tracks.lock().unwrap());
                self.remote_playlist_create(&target, value, tracks);
            }
            Some(id) => {
                self.playlists.lock().unwrap().rename(&id, &value);
                self.playlists_changed();
                self.refresh_if_showing(|p| matches!(p, PageKind::Playlist(x) if *x == id));
            }
            None => {
                let tracks = std::mem::take(&mut *self.dialog_tracks.lock().unwrap());
                let id = self.playlist_create(&value, tracks);
                self.open(PageKind::Playlist(id));
            }
        }
    }
}
