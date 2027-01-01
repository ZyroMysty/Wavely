//! Sortieren von Songlisten (Ticket #124): Wavely-Playlists, Lieblingssongs, Playlists der
//! Dienste und Lokale Musik lassen sich nach Titel, Künstler, Album, Dauer oder „Hinzugefügt“
//! sortieren. Die Wahl gilt pro Liste (`Settings::list_sort`, Schlüssel siehe `list_key`).
//!
//! Sortiert wird erst beim Anzeigen (`App::apply_sort` in `set_page`): Die geladenen bzw.
//! zwischengespeicherten Seiten bleiben in der Reihenfolge der Quelle, darum geht ein Wechsel
//! zurück zu „Standard“/„Eigene Reihenfolge“ ohne neues Laden. Abspielen und Zufall nehmen die
//! Songs der Seite, also die angezeigte Reihenfolge.

use std::{cmp::Ordering, sync::Arc};

use crate::{icon, nav::PageKind, pages::PageData, player::Track, App};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Field {
    Title,
    Artist,
    Album,
    Duration,
    Added,
}

pub const FIELDS: [Field; 5] = [Field::Title, Field::Artist, Field::Album, Field::Duration, Field::Added];

impl Field {
    fn id(self) -> &'static str {
        match self {
            Field::Title => "title",
            Field::Artist => "artist",
            Field::Album => "album",
            Field::Duration => "duration",
            Field::Added => "added",
        }
    }

    fn parse(s: &str) -> Option<Self> {
        FIELDS.into_iter().find(|f| f.id() == s)
    }

    fn name(self) -> &'static str {
        match self {
            Field::Title => "Titel",
            Field::Artist => "Künstler",
            Field::Album => "Album",
            Field::Duration => "Dauer",
            Field::Added => "Hinzugefügt",
        }
    }

    /// Beschriftung der Richtung (aufsteigend, absteigend)
    fn directions(self) -> (&'static str, &'static str) {
        match self {
            Field::Duration => ("Kürzeste zuerst", "Längste zuerst"),
            Field::Added => ("Älteste zuerst", "Neueste zuerst"),
            _ => ("A–Z", "Z–A"),
        }
    }
}

/// Gewählte Sortierung einer Liste; `field: None` = Standard bzw. eigene Reihenfolge
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Mode {
    pub field: Option<Field>,
    pub desc: bool,
}

impl Mode {
    /// „title-asc“, „added-desc“ …; alles andere (auch leer) = Standard
    pub fn parse(s: &str) -> Self {
        let (field, dir) = s.split_once('-').unwrap_or((s, "asc"));
        Self { field: Field::parse(field), desc: dir == "desc" }
    }

    pub fn to_setting(self) -> String {
        match self.field {
            Some(f) => format!("{}-{}", f.id(), if self.desc { "desc" } else { "asc" }),
            None => String::new(),
        }
    }

    /// Text auf dem Knopf
    pub fn label(self) -> String {
        match self.field {
            None => "Sortieren".into(),
            Some(f @ (Field::Duration | Field::Added)) => {
                let (asc, desc) = f.directions();
                (if self.desc { desc } else { asc }).into()
            }
            Some(f) => {
                let (asc, desc) = f.directions();
                format!("{} {}", f.name(), if self.desc { desc } else { asc })
            }
        }
    }
}

/// Text zum Vergleichen: Groß/klein und Umlaute bzw. Akzente egal
fn fold(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.trim().chars().flat_map(char::to_lowercase) {
        match c {
            'ä' | 'á' | 'à' | 'â' | 'å' | 'ã' => out.push('a'),
            'ö' | 'ó' | 'ò' | 'ô' | 'ø' | 'õ' => out.push('o'),
            'ü' | 'ú' | 'ù' | 'û' => out.push('u'),
            'é' | 'è' | 'ê' | 'ë' => out.push('e'),
            'í' | 'ì' | 'î' | 'ï' => out.push('i'),
            'ñ' => out.push('n'),
            'ç' => out.push('c'),
            'ß' => out.push_str("ss"),
            c => out.push(c),
        }
    }
    out
}

/// Vergleich zweier Werte; fehlende Werte stehen immer am Ende (auch absteigend)
fn compare_opt<T: Ord>(a: Option<T>, b: Option<T>, desc: bool) -> Ordering {
    match (a, b) {
        (Some(a), Some(b)) => {
            if desc {
                b.cmp(&a)
            } else {
                a.cmp(&b)
            }
        }
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => Ordering::Equal,
    }
}

fn text_key(s: Option<&str>) -> Option<String> {
    s.map(fold).filter(|s| !s.is_empty())
}

/// Neue Reihenfolge (Indizes in `tracks`); gleiche Werte behalten ihre Reihenfolge.
/// `added`: Zeitpunkt des Hinzufügens je Song (falls bekannt).
pub fn order(tracks: &[Track], mode: Mode, added: &dyn Fn(usize, &Track) -> Option<u64>) -> Vec<usize> {
    let mut idx: Vec<usize> = (0..tracks.len()).collect();
    let Some(field) = mode.field else { return idx };
    let desc = mode.desc;
    match field {
        Field::Title | Field::Artist | Field::Album => {
            let keys: Vec<Option<String>> = tracks
                .iter()
                .map(|t| match field {
                    Field::Title => text_key(Some(&t.title)),
                    Field::Artist => text_key(t.artist.as_deref()).or_else(|| text_key(t.artists.first().map(|a| a.name.as_str()))),
                    _ => text_key(t.album.as_deref()),
                })
                .collect();
            // Bei gleichem Künstler/Album nach Titel, damit die Liste ruhig aussieht
            let titles: Vec<String> = tracks.iter().map(|t| fold(&t.title)).collect();
            idx.sort_by(|&a, &b| {
                compare_opt(keys[a].as_ref(), keys[b].as_ref(), desc).then_with(|| {
                    if field == Field::Title {
                        Ordering::Equal
                    } else {
                        titles[a].cmp(&titles[b])
                    }
                })
            });
        }
        Field::Duration => {
            // Ganze Millisekunden (f64 lässt sich nicht direkt ordnen); 0 = unbekannt
            let keys: Vec<Option<u64>> =
                tracks.iter().map(|t| (t.duration > 0.0).then(|| (t.duration * 1000.0) as u64)).collect();
            idx.sort_by(|&a, &b| compare_opt(keys[a], keys[b], desc));
        }
        Field::Added => {
            let keys: Vec<Option<u64>> = tracks.iter().enumerate().map(|(i, t)| added(i, t)).collect();
            if keys.iter().all(Option::is_none) {
                // Nichts bekannt: Reihenfolge der Quelle gilt als Reihenfolge des Hinzufügens
                if desc {
                    idx.reverse();
                }
            } else {
                idx.sort_by(|&a, &b| compare_opt(keys[a], keys[b], desc));
            }
        }
    }
    idx
}

/// Sortierbare Liste: Schlüssel für die gemerkte Wahl und ob sich die Songs selbst ordnen lassen
pub struct ListInfo {
    pub key: String,
    /// Wavely-Playlist: Standard heißt „Eigene Reihenfolge“ und Songs lassen sich ziehen
    pub own: bool,
}

/// Welche Seiten sich sortieren lassen (Alben und Suchergebnisse nicht)
pub fn list_info(page: &PageKind) -> Option<ListInfo> {
    use crate::{soundcloud_view::ScPage, spotify_view::SpPage, youtube::YtPage};
    let (key, own) = match page {
        PageKind::Playlist(id) => (format!("wavely:{id}"), true),
        PageKind::Local => ("local".to_string(), false),
        PageKind::Auto(id) => (format!("auto:{id}"), false),
        PageKind::Yt(YtPage::Collection { kind, id, .. }) if kind != "album" => (format!("youtube:{id}"), false),
        PageKind::Sp(SpPage::Collection { kind, id, .. }) if kind != "album" => (format!("spotify:{id}"), false),
        PageKind::Sc(ScPage::Collection { id, .. }) => (format!("soundcloud:{id}"), false),
        _ => return None,
    };
    Some(ListInfo { key, own })
}

impl App {
    /// Sortierung der Liste anwenden und den Knopf „Sortieren“ dazulegen.
    /// Gibt zurück, ob Songs per Ziehen umgeordnet werden dürfen (nur „Eigene Reihenfolge“).
    pub fn apply_sort(&self, page_kind: &PageKind, data: &mut PageData) -> bool {
        let Some(info) = list_info(page_kind) else { return true };
        let track_rows: Vec<usize> = data.rows.iter().enumerate().filter(|(_, r)| r.kind == "track").map(|(i, _)| i).collect();
        let Some(buttons) = data.rows.iter().position(|r| r.kind == "buttons") else { return true };
        if track_rows.len() < 2 || data.problem.is_some() {
            return true;
        }
        let mode = self.list_sort(&info.key);
        data.rows[buttons].cards.push(crate::pages::CardData {
            title: mode.label(),
            subtitle: icon::SORT.into(),
            art: None,
            round: false,
            target: crate::pages::Target::Action("sort-menu".into()),
        });
        if mode.field.is_none() {
            return true;
        }
        // Songs der Liste (Zeilen in Anzeige-Reihenfolge) neu ordnen
        let slots: Vec<usize> = track_rows.iter().filter_map(|&r| data.rows[r].track).collect();
        let list: Vec<Track> = slots.iter().map(|&s| data.tracks[s].clone()).collect();
        let added_of: Box<dyn Fn(usize, &Track) -> Option<u64>> = match page_kind {
            PageKind::Playlist(id) => {
                let playlists = self.playlists.lock().unwrap();
                let added: std::collections::HashMap<String, u64> = playlists
                    .get(id)
                    .map(|p| p.items.iter().map(|i| (crate::wavely::key_of(&i.track), i.added_at)).collect())
                    .unwrap_or_default();
                Box::new(move |_, t| added.get(&crate::wavely::key_of(t)).copied())
            }
            // Lokale Musik: Änderungsdatum der Datei (nur wenn danach sortiert wird)
            PageKind::Local => Box::new(|_, t| {
                let path = t.path.as_ref()?;
                let modified = std::fs::metadata(path).ok()?.modified().ok()?;
                modified.duration_since(std::time::UNIX_EPOCH).ok().map(|d| d.as_millis() as u64)
            }),
            // Automatische Playlists: zuletzt gehört bzw. entdeckt
            PageKind::Auto(id) => {
                let added = crate::auto_playlists::added_of(self, id);
                Box::new(move |_, t| added.get(&crate::wavely::key_of(t)).copied())
            }
            _ => Box::new(|_, _| None),
        };
        let new_order = order(&list, mode, &*added_of);
        for (k, &slot) in slots.iter().enumerate() {
            data.tracks[slot] = list[new_order[k]].clone();
        }
        false
    }

    /// Gemerkte Sortierung einer Liste
    pub fn list_sort(&self, key: &str) -> Mode {
        self.settings.lock().unwrap().list_sort.get(key).map(|s| Mode::parse(s)).unwrap_or_default()
    }

    fn current_list(&self) -> Option<ListInfo> {
        list_info(&self.displayed_page())
    }

    /// Menü am Knopf „Sortieren“: Reihenfolge, darunter die Richtung (Menü bleibt beim Wählen offen)
    pub fn open_sort_menu(self: &Arc<Self>) {
        let Some(info) = self.current_list() else { return };
        let mode = self.list_sort(&info.key);
        let check = |on: bool| if on { icon::CHECK } else { "" };
        let mut items = vec![crate::MenuItem {
            id: "sort:none".into(),
            label: if info.own || self.own_youtube_playlist().is_some() { "Eigene Reihenfolge" } else { "Standard" }.into(),
            icon: check(mode.field.is_none()).into(),
            separator: false,
            chevron: false,
        }];
        for (i, f) in FIELDS.into_iter().enumerate() {
            items.push(crate::MenuItem {
                id: format!("sort:{}", f.id()).into(),
                label: f.name().into(),
                icon: check(mode.field == Some(f)).into(),
                separator: i == 0,
                chevron: false,
            });
        }
        if let Some(f) = mode.field {
            let (asc, desc) = f.directions();
            for (i, (id, label, on)) in [("sort:asc", asc, !mode.desc), ("sort:desc", desc, mode.desc)].into_iter().enumerate() {
                items.push(crate::MenuItem { id: id.into(), label: label.into(), icon: check(on).into(), separator: i == 0, chevron: false });
            }
        }
        let (x, y, top) = *self.home.menu_at.lock().unwrap();
        *self.menu.lock().unwrap() = None;
        self.ui(move |ui| {
            use slint::ComponentHandle;
            let m = ui.global::<crate::Menu>();
            m.set_items(slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(items))));
            m.set_x(x);
            m.set_y(y);
            m.set_top(top);
            m.set_open(true);
        });
    }

    /// Wahl im Sortier-Menü (`sort:…`); gibt zurück, ob es eine war
    pub fn sort_menu_pick(self: &Arc<Self>, id: &str) -> bool {
        let Some(arg) = id.strip_prefix("sort:") else { return false };
        let Some(info) = self.current_list() else {
            self.close_menu();
            return true;
        };
        let mut mode = self.list_sort(&info.key);
        match arg {
            "none" => mode.field = None,
            "asc" => mode.desc = false,
            "desc" => mode.desc = true,
            f => {
                let Some(field) = Field::parse(f) else { return true };
                if mode.field != Some(field) {
                    // Neu gewählt: „Hinzugefügt“ zuerst die neuesten, sonst aufsteigend
                    mode.desc = field == Field::Added;
                }
                mode.field = Some(field);
            }
        }
        self.set_list_sort(&info.key, mode);
        self.open_sort_menu();
        true
    }

    /// Sortierung einer Liste merken und die Seite neu zeigen
    pub fn set_list_sort(self: &Arc<Self>, key: &str, mode: Mode) {
        {
            let mut s = self.settings.lock().unwrap();
            if mode.field.is_none() {
                s.list_sort.remove(key);
            } else {
                s.list_sort.insert(key.to_string(), mode.to_setting());
            }
        }
        self.save_settings();
        self.render();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn t(title: &str, artist: Option<&str>, album: Option<&str>, duration: f64) -> Track {
        Track {
            source: "local".into(),
            id: title.into(),
            title: title.into(),
            artist: artist.map(Into::into),
            album: album.map(Into::into),
            duration,
            ..Default::default()
        }
    }

    fn titles(tracks: &[Track], mode: &str, added: &dyn Fn(usize, &Track) -> Option<u64>) -> Vec<String> {
        order(tracks, Mode::parse(mode), added).into_iter().map(|i| tracks[i].title.clone()).collect()
    }

    fn none(_: usize, _: &Track) -> Option<u64> {
        None
    }

    #[test]
    fn modes_round_trip() {
        for s in ["title-asc", "title-desc", "artist-asc", "album-desc", "duration-asc", "added-desc"] {
            assert_eq!(Mode::parse(s).to_setting(), s);
        }
        assert_eq!(Mode::parse(""), Mode::default());
        assert_eq!(Mode::parse("quatsch-desc").field, None);
        assert_eq!(Mode::parse("title").to_setting(), "title-asc");
        assert_eq!(Mode::parse("").label(), "Sortieren");
        assert_eq!(Mode::parse("title-desc").label(), "Titel Z–A");
        assert_eq!(Mode::parse("added-desc").label(), "Neueste zuerst");
    }

    #[test]
    fn sorts_by_text_fields() {
        let list = vec![
            t("zebra", Some("Björk"), Some("B"), 200.0),
            t("Äpfel", Some("ABBA"), None, 100.0),
            t("banane", None, Some("a"), 0.0),
            t("Apfel", Some("björk"), Some("C"), 300.0),
        ];
        assert_eq!(titles(&list, "", &none), ["zebra", "Äpfel", "banane", "Apfel"]);
        // Umlaute wie Grundbuchstaben, gleiche Werte behalten ihre Reihenfolge
        assert_eq!(titles(&list, "title-asc", &none), ["Äpfel", "Apfel", "banane", "zebra"]);
        assert_eq!(titles(&list, "title-desc", &none), ["zebra", "banane", "Äpfel", "Apfel"]);
        // Ohne Künstler bzw. Album immer am Ende; gleicher Künstler nach Titel
        assert_eq!(titles(&list, "artist-asc", &none), ["Äpfel", "Apfel", "zebra", "banane"]);
        assert_eq!(titles(&list, "artist-desc", &none), ["Apfel", "zebra", "Äpfel", "banane"]);
        assert_eq!(titles(&list, "album-asc", &none), ["banane", "zebra", "Apfel", "Äpfel"]);
        assert_eq!(titles(&list, "album-desc", &none), ["Apfel", "zebra", "banane", "Äpfel"]);
    }

    #[test]
    fn sorts_by_duration_and_added() {
        let list = vec![t("a", None, None, 200.0), t("b", None, None, 0.0), t("c", None, None, 100.5), t("d", None, None, 100.4)];
        assert_eq!(titles(&list, "duration-asc", &none), ["d", "c", "a", "b"]);
        assert_eq!(titles(&list, "duration-desc", &none), ["a", "c", "d", "b"]);
        let added = |i: usize, _: &Track| [Some(30), Some(10), None, Some(20)][i];
        assert_eq!(titles(&list, "added-asc", &added), ["b", "d", "a", "c"]);
        assert_eq!(titles(&list, "added-desc", &added), ["a", "d", "b", "c"]);
        // Unbekannt: Reihenfolge der Quelle bzw. umgekehrt
        assert_eq!(titles(&list, "added-asc", &none), ["a", "b", "c", "d"]);
        assert_eq!(titles(&list, "added-desc", &none), ["d", "c", "b", "a"]);
    }
}
