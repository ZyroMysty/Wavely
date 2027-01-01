//! Kontextmenü für Songs (wie TrackMenu.svelte), Warteschlange, Likes und kurze Meldungen.

use std::sync::{atomic::Ordering, Arc};

use slint::{ComponentHandle, ModelRc, VecModel};

use crate::{icon, player::Track, services::ytm, youtube::YtPage, App, Menu, MenuItem, Toast};

/// Wofür das Menü gerade offen ist
#[derive(Clone)]
pub struct MenuContext {
    pub track: Track,
    /// Aus der Warteschlange geöffnet (Index)
    pub queue_index: Option<usize>,
    /// Aus einer Wavely-Playlist geöffnet (Playlist-ID, Eintrag)
    pub playlist: Option<(String, usize)>,
    /// Aus einer eigenen YouTube-Playlist geöffnet (Playlist-ID)
    pub yt_playlist: Option<String>,
}

fn item(id: &str, label: &str, icon: &str, separator: bool, chevron: bool) -> MenuItem {
    MenuItem { id: id.into(), label: label.into(), icon: icon.into(), separator, chevron }
}

impl App {
    /// Kurze Meldung. Fehler-Meldungen (`error`) sind Hinweise an den Nutzer und werden nicht
    /// gemeldet – technische Fehler gehen über `toast_problem`.
    pub fn toast(self: &Arc<Self>, text: &str, error: bool) {
        self.show_toast(text, error, None);
    }

    /// Fehler zeigen: einfacher Satz in der Meldung, Technik nur in den Fehlerbericht.
    /// `what`: was nicht geklappt hat („Die Playlist konnte nicht erstellt werden“).
    pub fn toast_problem(self: &Arc<Self>, area: &str, what: &str, detail: &str) {
        self.toast_problem_retry(area, what, detail, None::<fn()>);
    }

    /// Wie `toast_problem`, mit Knopf „Erneut versuchen“ (nur wenn es etwas bringen kann)
    pub fn toast_problem_retry(self: &Arc<Self>, area: &str, what: &str, detail: &str, retry: Option<impl Fn() + Send + Sync + 'static>) {
        let problem = crate::problem::Problem::quick(what, detail);
        problem.report(area);
        let retry: Option<Arc<dyn Fn() + Send + Sync>> = match retry {
            Some(f) if problem.cause.retryable() => Some(Arc::new(f)),
            _ => None,
        };
        self.show_toast(&problem.text, true, retry.map(|f| ("Erneut versuchen", f)));
    }

    /// Hinweis mit eigenem Knopf (z. B. „Neu anmelden“)
    pub fn toast_action(self: &Arc<Self>, text: &str, label: &'static str, action: impl Fn() + Send + Sync + 'static) {
        self.show_toast(text, true, Some((label, Arc::new(action))));
    }

    /// Frage mit Knopf (kein Fehler), bleibt länger stehen
    pub fn toast_offer(self: &Arc<Self>, text: &str, label: &'static str, action: impl Fn() + Send + Sync + 'static) {
        self.show_toast_for(text, false, Some((label, Arc::new(action))), 20_000);
    }

    fn show_toast(self: &Arc<Self>, text: &str, error: bool, retry: Option<(&'static str, Arc<dyn Fn() + Send + Sync>)>) {
        let ms = if retry.is_some() { 9000 } else if error { 6000 } else { 2800 };
        self.show_toast_for(text, error, retry, ms);
    }

    fn show_toast_for(self: &Arc<Self>, text: &str, error: bool, retry: Option<(&'static str, Arc<dyn Fn() + Send + Sync>)>, ms: u64) {
        if std::env::var_os("WAVELY_TEST_STEPS").is_some() {
            eprintln!("[toast] {text}");
        }
        let token = self.toast_token.fetch_add(1, Ordering::SeqCst) + 1;
        let can_retry = retry.is_some();
        let label = retry.as_ref().map(|(l, _)| *l).unwrap_or("Erneut versuchen");
        *self.toast_retry.lock().unwrap() = retry.map(|(_, f)| f);
        let text = text.to_string();
        let app = self.clone();
        self.ui(move |ui| {
            let t = ui.global::<Toast>();
            t.set_text(text.into());
            t.set_error(error);
            t.set_can_retry(can_retry);
            t.set_retry_label(label.into());
            t.set_visible(true);
            let weak = ui.as_weak();
            slint::Timer::single_shot(std::time::Duration::from_millis(ms), move || {
                if app.toast_token.load(Ordering::SeqCst) == token {
                    if let Some(ui) = weak.upgrade() {
                        ui.global::<Toast>().set_visible(false);
                    }
                }
            });
        });
    }

    /// Klick auf „Erneut versuchen“ in der Meldung
    pub fn toast_retry_clicked(self: &Arc<Self>) {
        self.toast_token.fetch_add(1, Ordering::SeqCst);
        let retry = self.toast_retry.lock().unwrap().take();
        self.ui(|ui| ui.global::<Toast>().set_visible(false));
        if let Some(retry) = retry {
            retry();
        }
    }

    pub fn open_track_menu(self: &Arc<Self>, context: MenuContext, x: f32, y: f32) {
        *self.menu.lock().unwrap() = Some(context);
        self.show_menu_page("main", x, y, -1.0);
    }

    /// Knopf „Zu Playlist hinzufügen“ in der Player-Leiste: gleich die Playlist-Auswahl des
    /// Track-Menüs für den laufenden Song, am Knopf (`top` = dessen Oberkante, geht nach oben auf)
    pub fn open_playlist_menu(self: &Arc<Self>, x: f32, y: f32, top: f32) {
        let Some(track) = self.state.lock().unwrap().current().cloned() else { return };
        *self.menu.lock().unwrap() = Some(MenuContext { track, queue_index: None, playlist: None, yt_playlist: None });
        self.show_menu_page("playlists", x, y, top);
    }

    /// Neue Einträge in die offene Playlist-Auswahl übernehmen (bleibt an ihrer Stelle)
    pub fn update_playlist_menu(self: &Arc<Self>) {
        use slint::Model;
        let Some(ui) = self.ui.upgrade() else { return };
        let m = ui.global::<Menu>();
        if m.get_open() && m.get_items().iter().any(|i| i.id == "new-playlist") {
            self.show_menu_page("playlists", -1.0, -1.0, -1.0);
        }
    }

    /// `x` < 0: an derselben Stelle wie bisher (Untermenü)
    fn show_menu_page(self: &Arc<Self>, page: &str, x: f32, y: f32, top: f32) {
        let Some(context) = self.menu.lock().unwrap().clone() else { return };
        let track = &context.track;
        let mut items = Vec::new();
        match page {
            "friends" => {
                for f in self.friends.friends.lock().unwrap().iter() {
                    items.push(item(&format!("send-friend:{}", f.uid), &f.name, icon::GROUP, false, false));
                }
            }
            "playlists" => {
                use crate::playlist_menu::Entry;
                self.refresh_remote_playlists();
                let entries = self.playlist_entries(track);
                // Nur ein Dienst: Linie unter „Neue Playlist…“ (sonst trennen die Überschriften)
                let single = !matches!(entries.first(), Some(Entry::Heading(_)));
                for (i, entry) in entries.into_iter().enumerate() {
                    items.push(match entry {
                        // Überschrift: ohne Kennung und Symbol
                        Entry::Heading(title) => item("", title, "", i > 0, false),
                        Entry::New(id) => item(id, "Neue Playlist…", icon::PLUS, false, false),
                        // Haken: Song ist schon in der Playlist
                        Entry::Playlist { id, name, has } => {
                            item(&id, &name, if has { icon::CHECK } else { icon::PLAYLIST_ADD }, single && i == 1, false)
                        }
                    });
                }
            }
            _ => {
                items.push(item("play-next", "Als Nächstes spielen", icon::PLAY_NEXT, false, false));
                items.push(item("add-queue", "Zur Warteschlange hinzufügen", icon::ADD_QUEUE, false, false));
                if track.source == "youtube" {
                    items.push(item("radio", "Radio starten", icon::RADIO, false, false));
                }
                items.push(item("playlists", "Zu Playlist hinzufügen", icon::PLAYLIST_ADD, true, true));
                if track.source == "youtube" && self.yt_logged_in.load(Ordering::Relaxed) {
                    let liked = self.liked.lock().unwrap().contains(&track.id);
                    items.push(item(
                        "like",
                        if liked { "Gefällt mir nicht mehr" } else { "Gefällt mir" },
                        if liked { icon::HEART } else { icon::HEART_OUTLINE },
                        true,
                        false,
                    ));
                }
                if self.account.logged_in().is_some()
                    && self.settings.lock().unwrap().module_on("friends")
                    && !self.friends.friends.lock().unwrap().is_empty()
                {
                    items.push(item("friends", "An Freund schicken", icon::GROUP, false, true));
                }
                if matches!(track.source.as_str(), "youtube" | "spotify" | "soundcloud") {
                    let saved = self.offline.path_of(&track.id).is_some();
                    items.push(item(
                        if saved { "offline-remove" } else { "offline-save" },
                        if saved { "Offline entfernen" } else { "Offline speichern" },
                        if saved { icon::TRASH } else { icon::DOWNLOAD },
                        true,
                        false,
                    ));
                }
                let artist = track.artists.iter().find(|a| a.id.is_some());
                let mut first_nav = true;
                if track.source == "youtube" {
                    if let Some(a) = artist {
                        items.push(item("artist", &format!("Zu {}", a.name), icon::MUSIC, true, false));
                        first_nav = false;
                    }
                    if track.album_id.is_some() {
                        items.push(item("album", "Zum Album", icon::QUEUE, first_nav, false));
                    }
                }
                if context.queue_index.is_some() {
                    items.push(item("remove-queue", "Aus der Warteschlange entfernen", icon::CLOSE, true, false));
                }
                let removable = context.playlist.as_ref().is_some_and(|(pid, index)| self.playlists.lock().unwrap().can_remove(pid, *index));
                if removable || context.yt_playlist.is_some() {
                    items.push(item("remove-playlist", "Aus dieser Playlist entfernen", icon::TRASH, true, false));
                }
            }
        }
        self.ui(move |ui| {
            let m = ui.global::<Menu>();
            m.set_items(ModelRc::from(std::rc::Rc::new(VecModel::from(items))));
            if x >= 0.0 {
                m.set_x(x);
                m.set_y(y);
                m.set_top(top);
            }
            m.set_open(true);
        });
    }

    /// Discord-Status zum laufenden Song (Verbindung im Hintergrund, Discord kann fehlen)
    pub fn send_presence(self: &Arc<Self>) {
        // Freunde sehen, was ich höre (schreibt nur bei Änderungen)
        self.share_activity();
        // Automatische Tests sollen keinen Discord-Status setzen
        if std::env::var_os("WAVELY_TEST_STEPS").is_some() || std::env::var_os("WAVELY_TEST_PLAY").is_some() {
            return;
        }
        let (enabled, display) = {
            let s = self.settings.lock().unwrap();
            (s.discord_enabled, s.discord_display.clone())
        };
        let app = self.clone();
        self.rt.spawn_blocking(move || {
            let mut presence = app.presence.lock().unwrap();
            // Erst jetzt nachsehen: Bei schnellem Pause/Play können sich die Aufrufe überholen.
            // Pausiert: gar nichts anzeigen
            let track = {
                let s = app.state.lock().unwrap();
                s.current().filter(|_| s.playing).cloned().map(|t| (t, s.position, s.duration))
            };
            match track {
                Some((t, position, duration)) if enabled => presence.set(&crate::services::presence::Track {
                    title: t.title,
                    artist: t.artist.unwrap_or_else(|| "Unbekannter Künstler".into()),
                    album: t.album,
                    artwork: t.artwork_url,
                    url: t.url,
                    position,
                    duration,
                    display: Some(display),
                }),
                _ => presence.clear(),
            }
        });
    }

    /// Medientasten und Taskleisten-Buttons
    pub fn windows_action(self: &Arc<Self>, action: &str) {
        let playing = self.state.lock().unwrap().playing;
        match action {
            "play" if !playing => self.toggle_play(),
            "pause" if playing => self.toggle_play(),
            "toggle" => self.toggle_play(),
            "volume-up" | "volume-down" => {
                let volume = self.state.lock().unwrap().volume;
                self.set_volume((volume + if action == "volume-up" { 0.05 } else { -0.05 }).clamp(0.0, 1.0));
                self.sync_player();
            }
            "next" => self.next(),
            "previous" => self.previous(),
            // Windows hat Fensterinhalt verworfen (Wiederherstellen nach Minimieren, Aufdecken)
            "repaint" => self.force_full_repaint(),
            "restored" => {
                // Sofort und noch einmal nach der Wiederherstellen-Animation
                self.force_full_repaint();
                let app = self.clone();
                slint::Timer::single_shot(std::time::Duration::from_millis(250), move || app.force_full_repaint());
            }
            // Symbol im Infobereich
            #[cfg(windows)]
            "show" => self.bring_to_front(),
            #[cfg(windows)]
            "mini" => self.open_mini_player(),
            #[cfg(windows)]
            "quit" => self.quit(),
            "like" => {
                // Taskleiste/Mini-Player: Hauptfenster ist evtl. nicht zu sehen → ohne Doppelt-Nachfrage
                let track = self.state.lock().unwrap().current().cloned();
                if let Some(track) = track {
                    self.set_like(track);
                }
            }
            _ => {}
        }
    }

    pub fn close_menu(self: &Arc<Self>) {
        self.ui(|ui| {
            let m = ui.global::<Menu>();
            m.set_open(false);
            m.set_top(-1.0);
        });
    }

    /// Drei-Punkte-Menü der Wiedergabeleiste (seltene Knöpfe). Untermenüs öffnen an derselben Stelle.
    pub fn open_more_menu(self: &Arc<Self>, x: f32, y: f32) {
        *self.more_menu_at.lock().unwrap() = (x, y);
        let together_on = self.settings.lock().unwrap().module_on("together");
        let sleep_active = self.sleep_until.lock().unwrap().is_some() || self.sleep_end_of_track.load(Ordering::Relaxed);
        let mut items = Vec::new();
        if together_on {
            let label = if self.room.lock().unwrap().is_some() { "Zusammen hören (aktiv)" } else { "Zusammen hören" };
            items.push(item("more:together", label, icon::GROUP, false, true));
        }
        items.push(item("more:sleep", if sleep_active { "Schlaf-Timer (läuft)" } else { "Schlaf-Timer" }, icon::BEDTIME, false, true));
        items.push(item("more:sound", "Klang (Equalizer, Tempo)", icon::EQUALIZER, false, false));
        items.push(item("more:mini", "Mini-Player", icon::MINI_PLAYER, false, false));
        *self.menu.lock().unwrap() = None;
        self.ui(move |ui| {
            let m = ui.global::<crate::Menu>();
            m.set_items(slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(items))));
            m.set_x(x);
            m.set_y(y);
            m.set_open(true);
        });
    }

    pub fn menu_pick(self: &Arc<Self>, id: &str) {
        if let Some(arg) = id.strip_prefix("more:") {
            let (x, y) = *self.more_menu_at.lock().unwrap();
            match arg {
                "together" => self.open_together_menu(x, y),
                "sleep" => self.open_sleep_menu(x, y),
                "sound" => {
                    self.close_menu();
                    *self.settings_tab.lock().unwrap() = "sound".into();
                    self.ui(|ui| ui.global::<crate::SettingsTabs>().set_current("sound".into()));
                    self.show_view("settings");
                }
                "mini" => {
                    self.close_menu();
                    #[cfg(windows)]
                    self.open_mini_player();
                }
                _ => self.close_menu(),
            }
            return;
        }
        if self.home_menu_pick(id) || self.sort_menu_pick(id) {
            return;
        }
        if let Some(arg) = id.strip_prefix("together:") {
            self.together_action(arg);
            return;
        }
        if let Some(arg) = id.strip_prefix("sleep:") {
            self.sleep_action(arg);
            return;
        }
        if let Some(version) = id.strip_prefix("version:") {
            self.close_menu();
            self.install_version(version);
            return;
        }
        if let Some(device) = id.strip_prefix("device:") {
            self.close_menu();
            self.setting_action(&format!("outputDevice={device}"));
            self.toast(if device.is_empty() { "Ausgabe: Windows-Standard" } else { device }, false);
            return;
        }
        match id {
            "account:" => {
                self.close_menu();
                return;
            }
            "account:settings" => {
                self.close_menu();
                self.show_view("settings");
                return;
            }
            "account:logout" => {
                self.close_menu();
                self.youtube_logout();
                return;
            }
            _ => {}
        }
        // Auswahl einer Einstellung (Menü einer Auswahl-Zeile)
        if let Some(action) = id.strip_prefix("set:") {
            self.close_menu();
            self.setting_action(action);
            return;
        }
        let Some(context) = self.menu.lock().unwrap().clone() else { return };
        if id == "playlists" || id == "friends" {
            // Untermenü an gleicher Stelle
            self.show_menu_page(id, -1.0, -1.0, -1.0);
            return;
        }
        self.close_menu();
        let track = context.track.clone();
        match id {
            "play-next" => self.play_next(track),
            "add-queue" => self.add_to_queue(track),
            "radio" => self.start_radio(track),
            "like" => self.toggle_like(track),
            "artist" => {
                if let Some(a) = track.artists.iter().find(|a| a.id.is_some()) {
                    self.yt_open(YtPage::Artist { id: a.id.clone().unwrap_or_default(), name: a.name.clone() });
                }
            }
            "album" => {
                if let Some(album_id) = track.album_id.clone() {
                    self.yt_open(YtPage::Collection {
                        kind: "album".into(),
                        id: album_id,
                        title: track.album.clone().unwrap_or_default(),
                        art: track.artwork_url.clone(),
                    });
                }
            }
            "offline-save" => self.offline_save(vec![track], None),
            "offline-remove" => {
                self.offline.remove(None, Some(&track.id));
                self.toast("Offline entfernt", false);
                self.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Offline | crate::nav::PageKind::OfflineCollection(_)));
            }
            "remove-queue" => {
                if let Some(i) = context.queue_index {
                    self.remove_from_queue(i);
                }
            }
            "remove-playlist" => {
                if let Some((pid, index)) = context.playlist {
                    self.playlist_remove_item(&pid, index);
                } else if let Some(pid) = context.yt_playlist {
                    self.youtube_playlist_remove(pid, track);
                }
            }
            other => {
                if let Some(uid) = other.strip_prefix("send-friend:") {
                    self.friend_send_track(uid, track);
                } else {
                    self.playlist_pick(other, track);
                }
            }
        }
    }

    pub fn play_next(self: &Arc<Self>, track: Track) {
        if self.together_intercept(crate::together::Ctl::Add { tracks: vec![track.clone()], next: true }) {
            return;
        }
        let empty = {
            let mut s = self.state.lock().unwrap();
            match s.index {
                Some(i) => {
                    s.queue.insert(i + 1, track.clone());
                    s.original.push(track.clone());
                    false
                }
                None => true,
            }
        };
        if empty {
            self.play_list(vec![track], 0);
        } else {
            self.sync_queue();
            self.toast(&format!("„{}“ kommt als Nächstes", track.title), false);
        }
    }

    /// Vor den Autoplay-Vorschlägen anhängen
    pub fn add_to_queue(self: &Arc<Self>, track: Track) {
        if self.together_intercept(crate::together::Ctl::Add { tracks: vec![track.clone()], next: false }) {
            return;
        }
        let empty = {
            let mut s = self.state.lock().unwrap();
            if s.index.is_none() {
                true
            } else {
                let at = s.auto_from.unwrap_or(s.queue.len()).min(s.queue.len());
                s.queue.insert(at, track.clone());
                if let Some(a) = s.auto_from.as_mut() {
                    *a += 1;
                }
                s.original.push(track.clone());
                false
            }
        };
        if empty {
            self.play_list(vec![track], 0);
        } else {
            self.sync_queue();
            self.toast(&format!("„{}“ zur Warteschlange hinzugefügt", track.title), false);
        }
    }

    pub fn remove_from_queue(self: &Arc<Self>, index: usize) {
        if self.together_intercept(crate::together::Ctl::Remove(index)) {
            return;
        }
        self.remove_from_queue_now(index);
    }

    pub(crate) fn remove_from_queue_now(self: &Arc<Self>, index: usize) {
        {
            let mut s = self.state.lock().unwrap();
            if Some(index) == s.index || index >= s.queue.len() {
                return;
            }
            s.queue.remove(index);
            if let Some(i) = s.index {
                if index < i {
                    s.index = Some(i - 1);
                }
            }
            if let Some(a) = s.auto_from.as_mut() {
                if index < *a {
                    *a -= 1;
                }
            }
        }
        self.sync_queue();
        self.sync_player();
    }

    /// Song plus ähnliche Songs von YouTube Music
    pub fn start_radio(self: &Arc<Self>, seed: Track) {
        self.start_radio_named(seed, None);
    }

    /// Radio starten und unter „Weiterhören“ merken (`title`: Name des Mixes, sonst „Radio: Song“)
    pub fn start_radio_named(self: &Arc<Self>, seed: Track, title: Option<String>) {
        self.toast(&format!("Radio zu „{}“ wird gestartet…", seed.title), false);
        let app = self.clone();
        let again = seed.clone();
        self.rt.spawn(async move {
            match ytm::ytm_radio(&app.ytm, seed.id.clone()).await {
                Ok(mut radio) => {
                    if app.hide_ai() {
                        radio = ytm::hide_ai(&app.ytm, radio).await;
                    }
                    let key = format!("radio:{}:{}", seed.source, seed.id);
                    let subtitle = if title.is_some() { "Mix" } else { "Radio" }.to_string();
                    let art = seed.artwork_url.clone();
                    let title = title.unwrap_or_else(|| format!("Radio: {}", seed.title));
                    let list: Vec<Track> = std::iter::once(seed).chain(radio.into_iter().map(Track::from)).collect();
                    let _ = slint::invoke_from_event_loop(move || {
                        app.play_list(list, 0);
                        app.remember_context(key, title, subtitle, art);
                    });
                }
                Err(e) => {
                    let a = app.clone();
                    app.toast_problem_retry("radio", "Das Radio konnte nicht gestartet werden", &e.to_string(), Some(move || a.start_radio(again.clone())));
                }
            }
        });
    }

    pub fn toggle_like(self: &Arc<Self>, track: Track) {
        // Derselbe Song (anderer Upload, z. B. Musikvideo statt Song) schon gelikt? Erst nachfragen
        let liking = !self.liked.lock().unwrap().contains(&track.id);
        if liking && self.settings.lock().unwrap().detect_duplicates {
            let key = crate::dedupe::SongKey::of(&track);
            let other = self.liked_songs.lock().unwrap().iter().any(|(id, k)| *id != track.id && k.matches(&key));
            if other {
                let message = format!("„{}“ ist schon in „Musik, die ich mag“ – als anderer Upload desselben Songs.", track.title);
                self.ask_duplicate("dup-like", track, message, "Trotzdem liken");
                return;
            }
        }
        self.set_like(track);
    }

    /// Hinweis „Ist schon drin“ mit „Trotzdem …“ (Ziel `target` wird in dialog_confirm ausgeführt)
    pub fn ask_duplicate(self: &Arc<Self>, target: &str, track: Track, message: String, confirm: &'static str) {
        *self.dialog_tracks.lock().unwrap() = vec![track];
        *self.dialog_target.lock().unwrap() = Some(target.to_string());
        self.ui(move |ui| {
            let d = ui.global::<crate::Dialog>();
            d.set_title("Ist schon drin".into());
            d.set_message(message.into());
            d.set_confirm_text(confirm.into());
            d.set_open(true);
        });
    }

    /// Like setzen bzw. entfernen (ohne Nachfrage)
    pub fn set_like(self: &Arc<Self>, track: Track) {
        let liked = {
            let mut set = self.liked.lock().unwrap();
            let liked = !set.contains(&track.id);
            if liked {
                set.insert(track.id.clone());
            } else {
                set.remove(&track.id);
            }
            liked
        };
        self.sync_player();
        let app = self.clone();
        self.rt.spawn(async move {
            match app.with_yt_login(|| ytm::ytm_set_like(&app.ytm, track.id.clone(), liked)).await {
                Ok(()) => {
                    let mut songs = app.liked_songs.lock().unwrap();
                    songs.retain(|(id, _)| *id != track.id);
                    if liked {
                        songs.push((track.id.clone(), crate::dedupe::SongKey::of(&track)));
                    }
                    drop(songs);
                    app.toast(if liked { "Zu „Musik, die ich mag“ hinzugefügt" } else { "Aus „Musik, die ich mag“ entfernt" }, false)
                }
                Err(e) => {
                    // Zurücknehmen
                    let mut set = app.liked.lock().unwrap();
                    if liked {
                        set.remove(&track.id);
                    } else {
                        set.insert(track.id.clone());
                    }
                    drop(set);
                    app.sync_player();
                    let a = app.clone();
                    let track = track.clone();
                    app.toast_problem_retry("like", "„Gefällt mir“ hat nicht geklappt", &e.to_string(), Some(move || a.toggle_like(track.clone())));
                }
            }
        });
    }

    /// Likes und Kontoname von YouTube Music laden
    /// Kleines Menü anzeigen (Einträge: Kennung, Text, Symbol)
    pub fn simple_menu(self: &Arc<Self>, entries: Vec<(String, String, &'static str)>, x: f32, y: f32) {
        self.simple_menu_at(entries, x, y, -1.0);
    }

    /// Wie `simple_menu`, aber an einem Knopf (`top` = dessen Oberkante): passt es nicht darunter, geht es darüber auf
    pub fn simple_menu_at(self: &Arc<Self>, entries: Vec<(String, String, &'static str)>, x: f32, y: f32, top: f32) {
        let items: Vec<crate::MenuItem> = entries
            .into_iter()
            .map(|(id, label, icon)| crate::MenuItem { id: id.into(), label: label.into(), icon: icon.into(), separator: false, chevron: false })
            .collect();
        *self.menu.lock().unwrap() = None;
        self.ui(move |ui| {
            let m = ui.global::<crate::Menu>();
            m.set_items(ModelRc::from(std::rc::Rc::new(VecModel::from(items))));
            m.set_x(x);
            m.set_y(y);
            m.set_top(top);
            m.set_open(true);
        });
    }

    /// Konto-Knopf oben rechts (YouTube Music)
    pub fn open_account_menu(self: &Arc<Self>, x: f32, y: f32) {
        let name = self.ui.upgrade().map(|ui| ui.global::<crate::YouTube>().get_account_name().to_string()).unwrap_or_default();
        self.simple_menu(
            vec![
                ("account:".into(), name, crate::icon::YOUTUBE),
                ("account:settings".into(), "Einstellungen".into(), crate::icon::SETTINGS),
                ("account:logout".into(), "Abmelden".into(), crate::icon::LOGOUT),
            ],
            x,
            y,
        );
    }

    /// Ausgabegerät wählen (Player-Leiste)
    pub fn open_device_menu(self: &Arc<Self>, x: f32, y: f32) {
        let current = self.settings.lock().unwrap().output_device.clone();
        let mut entries = vec![(String::new(), "Windows-Standard".to_string())];
        entries.extend(crate::audio::device_names().into_iter().map(|n| (n.clone(), n)));
        let count = entries.len() as f32;
        let entries = entries
            .into_iter()
            .map(|(id, label)| {
                let icon = if id == current { crate::icon::CHECK } else { crate::icon::DEVICES };
                (format!("device:{id}"), label, icon)
            })
            .collect();
        // Menü über dem Knopf (etwa 40 px pro Eintrag)
        self.simple_menu(entries, x, (y - count * 40.0 - 12.0).max(8.0));
    }

    /// Klick auf den Künstler in der Player-Leiste
    pub fn open_current_artist(self: &Arc<Self>) {
        let Some(track) = self.state.lock().unwrap().current().cloned() else { return };
        let artist = track.artists.iter().find(|a| a.id.is_some()).cloned();
        match (track.source.as_str(), artist) {
            ("youtube", Some(a)) => self.yt_open(YtPage::Artist { id: a.id.unwrap_or_default(), name: a.name }),
            ("spotify", Some(a)) => self.open(crate::nav::PageKind::Sp(crate::spotify_view::SpPage::Artist { id: a.id.unwrap_or_default(), name: a.name })),
            _ => {
                // Ohne Künstler-ID: bei YouTube Music suchen
                let name = track.artists.first().map(|a| a.name.clone()).or(track.artist.clone()).unwrap_or_default();
                let name = name.split(',').next().unwrap_or("").trim().to_string();
                if !name.is_empty() {
                    if let Some(ui) = self.ui.upgrade() {
                        ui.global::<crate::YouTube>().set_query(name.clone().into());
                    }
                    self.yt_open(YtPage::Search(name));
                }
            }
        }
    }

    /// Einstellung „KI-Songs ausblenden“
    pub fn hide_ai(&self) -> bool {
        self.settings.lock().unwrap().hide_ai_songs
    }

    /// Öffnet den laufenden YouTube-Song auf youtube.com im Browser – als Musikvideo, wenn es eins
    /// gibt (Schalter „Song / Video“ in YouTube Music), sonst den Song selbst.
    pub fn open_current_video(self: &Arc<Self>) {
        let Some(track) = self.state.lock().unwrap().current().cloned() else { return };
        let valid = |id: &str| !id.is_empty() && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
        if track.source != "youtube" || !valid(&track.id) {
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            // Angemeldet kennt YouTube Music das Gegenstück genau; sonst über die Video-Suche
            let video = if app.yt_logged_in.load(std::sync::atomic::Ordering::Relaxed) {
                ytm::video_counterpart(&app.ytm, &track.id).await
            } else {
                let mut artists: Vec<String> = track.artists.iter().map(|a| a.name.clone()).collect();
                if artists.is_empty() {
                    artists.extend(track.artist.clone());
                }
                ytm::video_version(&app.ytm, &track.id, &track.title, &artists, track.duration).await
            };
            let id = video.filter(|v| valid(v)).unwrap_or(track.id);
            let url = format!("https://www.youtube.com/watch?v={id}");
            // Standardbrowser (wie bei Spotify/Last.fm); „explorer <url>“ öffnet je nach System den Explorer
            let _ = std::process::Command::new("rundll32").args(["url.dll,FileProtocolHandler", url.as_str()]).spawn();
        });
    }

    pub fn yt_init(self: &Arc<Self>) {
        self.yt_init_with(true);
    }

    fn yt_init_with(self: &Arc<Self>, may_refresh: bool) {
        if may_refresh {
            self.yt_checking.store(true, Ordering::Relaxed);
        }
        let app = self.clone();
        self.rt.spawn(async move {
            let logged_in = ytm::ytm_status(&app.ytm).await.unwrap_or(false);
            if !logged_in {
                app.yt_checking.store(false, Ordering::Relaxed);
            }
            app.yt_logged_in.store(logged_in, Ordering::Relaxed);
            app.ui(move |ui| ui.global::<crate::YouTube>().set_status(if logged_in { "loggedIn" } else { "loggedOut" }.into()));
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Yt(YtPage::Library))));
            if !logged_in {
                return;
            }
            if let Ok(library) = ytm::ytm_library(&app.ytm).await {
                *app.yt_playlists.lock().unwrap() =
                    library.playlists.into_iter().filter(|p| p.editable).map(|p| (p.id, p.title)).collect();
                app.update_remote_order();
            }
            let liked = ytm::ytm_liked_tracks(&app.ytm).await;
            let account = ytm::ytm_account(&app.ytm).await.ok();
            let photo = account.as_ref().and_then(|a| a.photo_url.clone());
            let name = account.and_then(|a| a.name);
            // Weder Likes noch Kontoname: Die übernommene Anmeldung gilt nicht mehr → neu anmelden
            if liked.is_err() && name.is_none() {
                // Erst versuchen, die Anmeldung im unsichtbaren Browser aufzufrischen
                if may_refresh {
                    let a = app.clone();
                    let _ = slint::invoke_from_event_loop(move || {
                        let b = a.clone();
                        a.youtube_refresh(move |ok| if ok { b.yt_init_with(false) } else { b.yt_expired() });
                    });
                } else {
                    app.yt_expired();
                }
                return;
            }
            if let Ok(tracks) = liked {
                let tracks: Vec<Track> = tracks.into_iter().map(Track::from).collect();
                *app.liked_songs.lock().unwrap() = tracks.iter().map(|t| (t.id.clone(), crate::dedupe::SongKey::of(t))).collect();
                *app.liked.lock().unwrap() = tracks.into_iter().map(|t| t.id).collect();
                app.sync_player();
            }
            let name = name.unwrap_or_default();
            if let Some(url) = photo {
                let weak = app.ui.clone();
                app.covers.load(&app, url, 96, move |image| {
                    if let Some(ui) = weak.upgrade() {
                        let y = ui.global::<crate::YouTube>();
                        y.set_account_photo(round_image(&image));
                        y.set_has_account_photo(true);
                    }
                });
            }
            let initial = name.trim().chars().next().map(|c| c.to_uppercase().to_string()).unwrap_or_default();
            app.ui(move |ui| {
                let y = ui.global::<crate::YouTube>();
                y.set_account_name(name.into());
                y.set_account_initial(initial.into());
            });
            // Prüfung fertig: Bibliothek mit Inhalt zeigen
            app.yt_checking.store(false, Ordering::Relaxed);
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Yt(YtPage::Library))));
        });
    }

    /// Anfrage an das YouTube-Konto. Ist die Anmeldung inzwischen abgelaufen (Google tauscht die
    /// Cookies regelmäßig aus), wird sie im unsichtbaren Browser erneuert und noch einmal gefragt.
    pub async fn with_yt_login<T, Fut>(self: &Arc<Self>, request: impl Fn() -> Fut) -> Result<T, String>
    where
        Fut: std::future::Future<Output = Result<T, String>>,
    {
        let started = std::time::Instant::now();
        let error = match request().await {
            Err(e) if crate::problem::classify(&e) == crate::problem::Cause::LoginExpired => e,
            result => return result,
        };
        if self.yt_renew_login(started).await {
            request().await
        } else {
            Err(error)
        }
    }

    /// `since`: Beginn der gescheiterten Anfrage – wurde seitdem schon erneuert, reicht das
    async fn yt_renew_login(self: &Arc<Self>, since: std::time::Instant) -> bool {
        let mut renewed = self.yt_renewed.lock().await;
        if renewed.is_some_and(|t| t > since) {
            return true;
        }
        // Beim Start abgelaufen: Dort wurde das Erneuern schon versucht
        if !self.yt_logged_in.load(Ordering::Relaxed) {
            return false;
        }
        let (tx, rx) = tokio::sync::oneshot::channel();
        let app = self.clone();
        let _ = slint::invoke_from_event_loop(move || app.youtube_refresh(move |ok| drop(tx.send(ok))));
        let mut ok = rx.await.unwrap_or(false);
        if !ok {
            // Vielleicht erneuert yt-dlp die Anmeldung gerade selbst
            tokio::time::sleep(std::time::Duration::from_secs(5)).await;
            match ytm::ytm_signed_in(&self.ytm).await {
                Some(true) => ok = true,
                Some(false) => self.yt_expired(),
                None => {}
            }
        }
        if ok {
            *renewed = Some(std::time::Instant::now());
        }
        ok
    }

    /// Die Anmeldung gilt nicht mehr → Anmelden-Knopf zeigen
    fn yt_expired(self: &Arc<Self>) {
        self.yt_logged_in.store(false, Ordering::Relaxed);
        self.yt_checking.store(false, Ordering::Relaxed);
        // Abgelaufene Cookies nicht mehr an yt-dlp geben: Ab-18-Songs zeigen dann „bitte anmelden“
        self.ytm.ytdlp.forget_login();
        self.ui(|ui| ui.global::<crate::YouTube>().set_status("loggedOut".into()));
        let a = self.clone();
        self.toast_action("Die Anmeldung bei YouTube Music ist abgelaufen.", "Neu anmelden", move || a.youtube_login());
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Yt(YtPage::Library) | crate::nav::PageKind::Settings));
        });
    }
}

/// Bild kreisrund ausschneiden (der Software-Renderer schneidet nicht rund zu)
fn round_image(image: &slint::Image) -> slint::Image {
    let Some(mut buffer) = image.to_rgba8() else { return image.clone() };
    let (w, h) = (buffer.width() as f32, buffer.height() as f32);
    let r = w.min(h) / 2.0;
    let width = buffer.width() as usize;
    for (i, px) in buffer.make_mut_slice().iter_mut().enumerate() {
        let (x, y) = ((i % width) as f32 + 0.5 - w / 2.0, (i / width) as f32 + 0.5 - h / 2.0);
        // Weicher Rand über einen Pixel
        let coverage = (r - (x * x + y * y).sqrt()).clamp(0.0, 1.0);
        px.a = (px.a as f32 * coverage) as u8;
    }
    slint::Image::from_rgba8(buffer)
}
