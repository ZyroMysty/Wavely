//! Ziehen & Ablegen (Gegenstück zu ui/drag.slint):
//! - Songs aus Seiten, Warteschlange und Verlauf auf Playlists, in die Warteschlange oder
//!   (Wavely-Playlist offen) an eine Stelle der Playlist ziehen; in eigenen YouTube-Playlists umordnen
//! - Dateien und Ordner aus dem Explorer in die Warteschlange, auf Playlists oder in die Lokale Musik
//!
//! Dateien: winit meldet `HoveredFile`/`DroppedFile`, aber keine Mausposition, solange Windows
//! zieht. Darum fragt ein Timer nur während dieser Zeit die Mausposition ab (sonst läuft nichts).

use std::{path::PathBuf, sync::Arc};

use slint::ComponentHandle;

use crate::{nav::PageKind, player::Track, services::library, App, AppWindow, Drag};

impl App {
    /// Song abgelegt (aus drag.slint): Herkunft, Zeile dort, Ziel, Einfügestelle
    pub fn drag_dropped(self: &Arc<Self>, source: &str, from: i32, target: &str, at: i32) {
        if from < 0 {
            return;
        }
        let from = from as usize;
        let track = match source {
            "page" => self.page_track(from).map(|(t, _)| t),
            "queue" => self.state.lock().unwrap().queue.get(from).cloned(),
            "side" => {
                let index = self.panel_rows.lock().unwrap().get(from).copied().flatten();
                index.and_then(|i| self.panel_tracks.lock().unwrap().get(i).cloned())
            }
            _ => None,
        };
        let Some(track) = track else { return };
        match target {
            "queue" if at >= 0 => {
                let gap = at as usize;
                if source == "queue" {
                    let to = if gap > from { gap - 1 } else { gap };
                    self.queue_move(from, to);
                } else {
                    self.queue_insert(vec![track], gap);
                }
            }
            "queue" | "queue-end" => {
                if source != "queue" {
                    self.add_to_queue(track);
                }
            }
            "page" => {
                // Sortiert angezeigt: keine Einfügestelle (die Oberfläche bietet dann auch keine an)
                if !self.ui.upgrade().is_none_or(|ui| ui.global::<crate::Page>().get_custom_order()) {
                    return;
                }
                if let Some(id) = self.own_youtube_playlist() {
                    let gap = (at >= 0).then(|| self.page_track((at / 2) as usize).map(|(_, i)| i + (at % 2) as usize)).flatten();
                    if let ("page", Some(gap), Some((_, index))) = (source, gap, self.page_track(from)) {
                        self.youtube_playlist_move(id, index, gap);
                    }
                    return;
                }
                let Some(PageKind::Playlist(id)) = self.current_page() else { return };
                // Angezeigte Zeile → Eintrag der Playlist (Doppelte können zusammengefasst sein)
                let entry = |track: &Track| {
                    self.playlists.lock().unwrap().get(&id).and_then(|p| p.items.iter().position(|i| crate::dedupe::same_entry(&i.track, track)))
                };
                // Einfügestelle: Zeile * 2 (+1 = darunter) → Lücke in der Playlist
                let gap = (at >= 0)
                    .then(|| self.page_track((at / 2) as usize).map(|(t, i)| entry(&t).unwrap_or(i) + (at % 2) as usize))
                    .flatten();
                if source == "page" {
                    let (Some(gap), Some((t, index))) = (gap, self.page_track(from)) else { return };
                    let index = entry(&t).unwrap_or(index);
                    if !self.playlists.lock().unwrap().can_edit(&id) {
                        self.toast("Die Reihenfolge dieser gemeinsamen Playlist kann nur der Besitzer ändern.", true);
                        return;
                    }
                    let moved = self.playlists.lock().unwrap().move_item(&id, index, gap);
                    if moved {
                        self.playlists_changed();
                        self.render();
                    }
                } else {
                    let len = self.playlists.lock().unwrap().get(&id).map_or(0, |p| p.items.len());
                    self.playlist_insert(&id, gap.unwrap_or(len), vec![track]);
                }
            }
            other => {
                if let Some(id) = other.strip_prefix("playlist:") {
                    self.playlist_add(id, vec![track]);
                }
            }
        }
    }

    /// Songs an Stelle `gap` in die Warteschlange einfügen (leer: gleich abspielen)
    pub fn queue_insert(self: &Arc<Self>, tracks: Vec<Track>, gap: usize) {
        if tracks.is_empty() {
            return;
        }
        if self.together_member().is_some() {
            let next = self.state.lock().unwrap().index.is_some_and(|i| gap == i + 1);
            self.together_intercept(crate::together::Ctl::Add { tracks, next });
            return;
        }
        self.queue_insert_now(tracks, gap);
    }

    pub(crate) fn queue_insert_now(self: &Arc<Self>, tracks: Vec<Track>, gap: usize) {
        self.queue_insert_with(tracks, gap, true);
    }

    /// `notify`: Meldung „… hinzugefügt“ zeigen
    pub(crate) fn queue_insert_with(self: &Arc<Self>, tracks: Vec<Track>, gap: usize, notify: bool) {
        if tracks.is_empty() {
            return;
        }
        let n = tracks.len();
        let first = tracks[0].title.clone();
        let empty = {
            let mut s = self.state.lock().unwrap();
            if s.index.is_none() || s.queue.is_empty() {
                true
            } else {
                let at = gap.min(s.queue.len());
                for (k, t) in tracks.iter().enumerate() {
                    s.queue.insert(at + k, t.clone());
                }
                s.index = s.index.map(|cur| if cur >= at { cur + n } else { cur });
                if let Some(a) = s.auto_from.as_mut() {
                    if at <= *a {
                        *a += n;
                    }
                }
                s.original.extend(tracks.iter().cloned());
                false
            }
        };
        if empty {
            self.play_list(tracks, 0);
            return;
        }
        self.sync_queue();
        self.sync_player();
        if !notify {
        } else if n == 1 {
            self.toast(&format!("„{first}“ zur Warteschlange hinzugefügt"), false);
        } else {
            self.toast(&format!("{n} Songs zur Warteschlange hinzugefügt"), false);
        }
    }

    /// Hinten anhängen (vor den Autoplay-Vorschlägen)
    pub fn queue_append(self: &Arc<Self>, tracks: Vec<Track>) {
        let gap = {
            let s = self.state.lock().unwrap();
            s.auto_from.unwrap_or(s.queue.len()).min(s.queue.len())
        };
        self.queue_insert(tracks, gap);
    }

    pub fn playlist_insert(self: &Arc<Self>, id: &str, at: usize, tracks: Vec<Track>) {
        // Derselbe Song aus einer anderen Quelle schon drin: wie beim Hinzufügen übers Menü erst nachfragen
        if let [track] = tracks.as_slice() {
            if self.settings.lock().unwrap().detect_duplicates {
                let playlists = self.playlists.lock().unwrap();
                let exact = playlists.get(id).is_some_and(|p| p.items.iter().any(|i| crate::dedupe::same_entry(&i.track, track)));
                let found = playlists.get(id).and_then(|p| {
                    let other = crate::dedupe::find_other(track, p.items.iter().map(|i| &i.track))?;
                    Some((p.name.clone(), other.clone()))
                });
                drop(playlists);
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
        let (added, name) = {
            let mut playlists = self.playlists.lock().unwrap();
            let added = playlists.insert(id, at, tracks.clone());
            (added, playlists.get(id).map(|p| p.name.clone()).unwrap_or_default())
        };
        match (added, tracks.first()) {
            (0, Some(t)) if tracks.len() == 1 => self.toast(&format!("„{}“ ist schon in „{name}“", t.title), false),
            (0, _) => self.toast(&format!("Schon alle in „{name}“"), false),
            _ => {
                self.playlists_changed();
                self.toast(&format!("Zu „{name}“ hinzugefügt"), false);
                self.render();
            }
        }
    }

    /// Dateien/Ordner aus dem Explorer abgelegt; `target`/`at` wie bei Songs
    pub fn files_dropped(self: &Arc<Self>, paths: Vec<PathBuf>, target: String, at: i32) {
        if paths.is_empty() {
            return;
        }
        let folders: Vec<String> = paths.iter().filter(|p| p.is_dir()).map(|p| p.to_string_lossy().into_owned()).collect();
        // Auf „Lokale Musik“: Ordner werden Musikordner
        if target == "local" && !folders.is_empty() {
            let mut settings = library::load_settings(&self.paths);
            let mut added = 0;
            for folder in &folders {
                if !settings.folders.contains(folder) {
                    settings.folders.push(folder.clone());
                    added += 1;
                }
            }
            if added > 0 {
                let _ = library::save_settings(&self.paths, &settings);
                self.local_scan();
                self.settings_changed();
            }
            let name = |f: &String| std::path::Path::new(f).file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or(f.clone());
            match (added, folders.len()) {
                (0, _) => self.toast("Schon in der Lokalen Musik", false),
                (1, 1) => self.toast(&format!("Ordner „{}“ zur Lokalen Musik hinzugefügt", name(&folders[0])), false),
                (n, _) => self.toast(&format!("{n} Ordner zur Lokalen Musik hinzugefügt"), false),
            }
            // Einzelne Dateien daneben kommen in die Warteschlange
            let files: Vec<PathBuf> = paths.into_iter().filter(|p| !p.is_dir()).collect();
            if files.is_empty() {
                return;
            }
            return self.files_dropped(files, String::new(), -1);
        }
        // Tags lesen dauert: im Hintergrund
        let app = self.clone();
        let only_files_on_local = target == "local";
        self.rt.spawn_blocking(move || {
            let mut list: Vec<String> = paths.iter().map(|p| p.to_string_lossy().into_owned()).collect();
            list.dedup();
            // Einzeln gezogene Dateien in der gezogenen Reihenfolge, Ordner sortiert
            let tracks: Vec<Track> = list.iter().flat_map(|p| library::scan(std::slice::from_ref(p))).map(Track::from).collect();
            let _ = slint::invoke_from_event_loop(move || {
                if tracks.is_empty() {
                    app.toast("Keine Musikdateien gefunden (MP3, FLAC, M4A, OGG, OPUS, WAV)", true);
                    return;
                }
                match target.as_str() {
                    "queue" if at >= 0 => app.queue_insert(tracks, at as usize),
                    t if t.starts_with("playlist:") => app.playlist_add(&t["playlist:".len()..], tracks),
                    _ => {
                        app.queue_append(tracks);
                        if only_files_on_local {
                            app.toast("Dateien sind in der Warteschlange. Ziehe einen Ordner hierher, um ihn zur Lokalen Musik hinzuzufügen.", false);
                        }
                    }
                }
            });
        });
    }
}

/// Song-Ablegen an Rust anbinden und Datei-Drops aus dem Explorer empfangen
pub fn install(app: &Arc<App>, ui: &AppWindow) {
    let a = app.clone();
    ui.global::<Drag>().on_dropped(move |source, from, target, at| a.drag_dropped(&source, from, &target, at));
    files::install(app, ui);
}

mod files {
    use std::{cell::RefCell, path::PathBuf, rc::Rc, sync::Arc, time::Duration};

    use slint::winit_030::{winit::event::WindowEvent, EventResult, WinitWindowAccessor};
    use slint::ComponentHandle;

    use crate::{App, AppWindow, Drag};

    #[derive(Default)]
    struct State {
        hovering: usize,
        dropped: Vec<PathBuf>,
        flush_pending: bool,
        poll: Option<slint::Timer>,
    }

    pub fn install(app: &Arc<App>, ui: &AppWindow) {
        let state = Rc::new(RefCell::new(State::default()));
        let weak = ui.as_weak();
        let app = app.clone();
        ui.window().on_winit_window_event(move |_, event| {
            let Some(ui) = weak.upgrade() else { return EventResult::Propagate };
            match event {
                // Zurück am PC: vielleicht wurde inzwischen am Handy gehört
                WindowEvent::Focused(true) => app.resume_check(),
                WindowEvent::HoveredFile(path) => {
                    let mut st = state.borrow_mut();
                    st.hovering += 1;
                    let d = ui.global::<Drag>();
                    if st.hovering == 1 {
                        d.set_file_folder(path.is_dir());
                        d.set_target("".into());
                        d.set_target_label("".into());
                        d.set_at(-1);
                        update_position(&ui);
                        // Nur während des Ziehens die Mausposition abfragen
                        let timer = slint::Timer::default();
                        let w = ui.as_weak();
                        timer.start(slint::TimerMode::Repeated, Duration::from_millis(33), move || {
                            if let Some(ui) = w.upgrade() {
                                update_position(&ui);
                            }
                        });
                        st.poll = Some(timer);
                    } else if path.is_dir() {
                        d.set_file_folder(true);
                    }
                    d.set_file_count(st.hovering as i32);
                    d.set_files(true);
                }
                WindowEvent::HoveredFileCancelled => {
                    let mut st = state.borrow_mut();
                    st.hovering = 0;
                    st.poll = None;
                    ui.global::<Drag>().set_files(false);
                }
                WindowEvent::DroppedFile(path) => {
                    let mut st = state.borrow_mut();
                    st.dropped.push(path.clone());
                    // Mehrere Dateien kommen einzeln nacheinander: gesammelt weitergeben
                    if !st.flush_pending {
                        st.flush_pending = true;
                        let state = state.clone();
                        let app = app.clone();
                        let w = ui.as_weak();
                        slint::Timer::single_shot(Duration::from_millis(30), move || {
                            let Some(ui) = w.upgrade() else { return };
                            let paths = {
                                let mut st = state.borrow_mut();
                                st.flush_pending = false;
                                st.hovering = 0;
                                st.poll = None;
                                std::mem::take(&mut st.dropped)
                            };
                            let d = ui.global::<Drag>();
                            let (target, at) = (d.get_target().to_string(), d.get_at());
                            d.set_files(false);
                            d.set_target("".into());
                            d.set_target_label("".into());
                            d.set_at(-1);
                            app.files_dropped(paths, target, at);
                        });
                    }
                }
                _ => {}
            }
            EventResult::Propagate
        });
    }

    /// Mausposition (Fensterkoordinaten in logischen Pixeln) nach Drag.x/y
    fn update_position(ui: &AppWindow) {
        #[cfg(windows)]
        {
            use windows::Win32::{Foundation::POINT, Graphics::Gdi::ScreenToClient, UI::WindowsAndMessaging::GetCursorPos};
            let Some(hwnd) = crate::win::hwnd(ui.window()) else { return };
            let mut p = POINT::default();
            unsafe {
                if GetCursorPos(&mut p).is_err() || !ScreenToClient(hwnd, &mut p).as_bool() {
                    return;
                }
            }
            let scale = ui.window().scale_factor().max(0.1);
            let d = ui.global::<Drag>();
            let (x, y) = (p.x as f32 / scale, p.y as f32 / scale);
            if d.get_x() != x || d.get_y() != y {
                d.set_x(x);
                d.set_y(y);
            }
        }
        #[cfg(not(windows))]
        let _ = ui;
    }
}
