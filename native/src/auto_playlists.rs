//! Automatische Playlists: Wavely füllt sie selbst aus der Hörstatistik (`stats/plays.jsonl`)
//! und den Punkten (neu entdeckte Songs) und erneuert sie regelmäßig.
//!
//! Gezeigt werden sie in der Seitenleiste (Abschnitt „Automatisch“) und auf der Startseite,
//! jeweils mit „Aktualisiert am …“. Listen mit zu wenig Songs bleiben dort ausgeblendet. Aus-
//! und einschalten lassen sie sich zusammen über „Abschnitte der Startseite“ (Einstellungen →
//! Darstellung → Startseite bzw. `Settings::home_auto`). Abspielen, Zufall und Sortieren gehen
//! wie bei anderen Listen; „Als Playlist speichern“ legt eine normale Wavely-Playlist als Kopie an.
//!
//! Gespeichert wird der zuletzt gebaute Stand in `auto_playlists.json`. Neu gebaut wird im
//! Hintergrund, sobald der Rhythmus der Liste (`Refresh`) einen neuen Zeitraum erreicht hat,
//! beim Start, beim Anzeigen der Startseite oder mit „Neu laden“ auf der Seite der Liste.
//!
//! ## Eine neue automatische Playlist hinzufügen
//!
//! 1. Eine Regel schreiben: `fn meine_regel(input: &Input) -> Vec<Song>`. `Input` enthält die
//!    Hörstatistik (`plays`, älteste zuerst), die neu entdeckten Songs (`discovered`), die
//!    aktuelle Zeit und den Beginn von Woche/Monat. Hilfen: `songs()` fasst die Hörstatistik
//!    je Song zusammen (Anzahl, Sekunden, erstes/letztes Hören), `heard()` sagt, ob ein Eintrag
//!    wirklich gehört (nicht nur angespielt) wurde.
//! 2. Einen Eintrag in `ALL` anlegen (ID, Name, Beschreibung, Symbol, Rhythmus, Mindestzahl,
//!    Hinweis für leere Listen, Regel). Die ID ist dauerhaft (Sortierung, „Weiterhören“).
//! 3. Optional ein Test unten in `tests`.
//!
//! Mehr ist nicht nötig: Seitenleiste, Startseite, Seite, Speichern und Sortieren nehmen alle
//! Einträge aus `ALL`.

use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
};

use serde::{Deserialize, Serialize};

use crate::{
    icon,
    nav::PageKind,
    pages::{CardData, PageData, Target},
    player::Track,
    story_stats::Play,
    store::now_ms,
    App, Nav, NavItem,
};

const DAY: u64 = 24 * 60 * 60 * 1000;

// --- Die Liste aller automatischen Playlists ---------------------------------------------

/// Wie oft eine Liste neu gebaut wird (immer zu Beginn des Zeitraums, Ortszeit)
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refresh {
    Daily,
    Weekly,
}

/// Eine automatische Playlist (Eintrag in `ALL`)
pub struct AutoPlaylist {
    /// Dauerhafte Kennung (für gespeicherten Stand, Sortierung und „Weiterhören“)
    pub id: &'static str,
    pub name: &'static str,
    /// Kurz, steht unter dem Namen auf der Seite
    pub description: &'static str,
    /// SVG-Pfad (siehe icon.rs) für die Seitenleiste
    pub icon: &'static str,
    pub refresh: Refresh,
    /// Weniger Songs: in Seitenleiste und Startseite ausblenden, auf der Seite `empty_hint` zeigen
    pub min_songs: usize,
    pub empty_hint: &'static str,
    /// Die Regel: welche Songs in welcher Reihenfolge
    pub rule: fn(&Input) -> Vec<Song>,
}

pub const ALL: &[AutoPlaylist] = &[
    AutoPlaylist {
        id: "top-month",
        name: "Deine Top 50 diesen Monat",
        description: "Deine meistgehörten Songs seit Monatsbeginn",
        icon: icon::INSIGHTS,
        refresh: Refresh::Daily,
        min_songs: 5,
        empty_hint: "Diesen Monat hast du noch zu wenig gehört – nach ein paar Songs erscheinen hier deine Lieblinge.",
        rule: top_month,
    },
    AutoPlaylist {
        id: "discovered-week",
        name: "Entdeckt diese Woche",
        description: "Songs, die du diese Woche zum ersten Mal gehört hast",
        icon: icon::NEW_RELEASES,
        refresh: Refresh::Daily,
        min_songs: 3,
        empty_hint: "Diese Woche hast du noch keine neuen Songs entdeckt. Jeder neue Song bringt auch Punkte.",
        rule: discovered_week,
    },
    AutoPlaylist {
        id: "forgotten",
        name: "Lange nicht gehört",
        description: "Früher oft gehört, seit Wochen nicht mehr",
        icon: icon::HISTORY,
        refresh: Refresh::Weekly,
        min_songs: 5,
        empty_hint: "Dafür ist dein Verlauf noch zu kurz: Hier landen Songs, die du früher oft gehört hast und seit Wochen nicht mehr.",
        rule: forgotten,
    },
];

pub fn find(id: &str) -> Option<&'static AutoPlaylist> {
    ALL.iter().find(|a| a.id == id)
}

// --- Regeln -------------------------------------------------------------------------------

/// Alles, was eine Regel braucht
pub struct Input<'a> {
    /// Hörstatistik, älteste zuerst
    pub plays: &'a [Play],
    /// Neu entdeckte Songs aus den Punkten: Song-ID (`song_key`) → Zeitpunkt
    pub discovered: &'a HashMap<String, u64>,
    /// Davor Gehörtes gilt als bekannt (Beginn der Punkte, siehe points.rs)
    pub known_before: u64,
    pub now: u64,
    pub week_start: u64,
    pub month_start: u64,
}

/// Ein Song einer automatischen Playlist; `at` dient der Sortierung „Hinzugefügt“
/// (zuletzt gehört bzw. entdeckt)
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Song {
    pub track: Track,
    pub at: u64,
}

/// Wirklich gehört (nicht nur angespielt): mindestens 30 s oder die Hälfte des Songs
pub fn heard(p: &Play) -> bool {
    p.s >= 30 || (p.d > 0.0 && p.s as f64 >= p.d * 0.5)
}

/// Derselbe Song aus verschiedenen Quellen zählt zusammen (wie bei den Punkten)
pub fn song_key(t: &Track) -> String {
    crate::points::song_id(t).unwrap_or_else(|| crate::wavely::key_of(t))
}

/// Hörstatistik je Song zusammengefasst
#[derive(Clone, Debug)]
pub struct SongStats {
    /// Aus dem jüngsten Eintrag (aktuelle Quelle und Cover)
    pub track: Track,
    /// Wirklich gehört (`heard`), insgesamt und seit `since`
    pub plays: usize,
    pub plays_since: usize,
    pub seconds_since: u64,
    pub first: u64,
    pub last: u64,
    pub last_since: u64,
}

/// Je Song: Anzahl, Sekunden, erstes und letztes Hören (`since` für Zeiträume wie „diesen Monat“)
pub fn songs(plays: &[Play], since: u64) -> HashMap<String, SongStats> {
    let mut map: HashMap<String, SongStats> = HashMap::new();
    for p in plays {
        let track = p.track();
        if track.title.is_empty() && track.id.is_empty() {
            continue;
        }
        let e = map.entry(song_key(&track)).or_insert_with(|| SongStats {
            track: track.clone(),
            plays: 0,
            plays_since: 0,
            seconds_since: 0,
            first: p.t,
            last: 0,
            last_since: 0,
        });
        e.first = e.first.min(p.t);
        if p.t >= e.last {
            e.last = p.t;
            e.track = track;
        }
        if heard(p) {
            e.plays += 1;
            if p.t >= since {
                e.plays_since += 1;
                e.seconds_since += p.s;
                e.last_since = e.last_since.max(p.t);
            }
        }
    }
    map
}

/// Meistgehört seit Monatsbeginn (Gleichstand: länger gehört, dann zuletzt gehört)
fn top_month(input: &Input) -> Vec<Song> {
    let mut list: Vec<SongStats> = songs(input.plays, input.month_start).into_values().filter(|s| s.plays_since > 0).collect();
    list.sort_by(|a, b| {
        b.plays_since.cmp(&a.plays_since).then(b.seconds_since.cmp(&a.seconds_since)).then(b.last_since.cmp(&a.last_since))
    });
    list.into_iter().take(50).map(|s| Song { track: s.track, at: s.last_since }).collect()
}

/// Erst diese Woche zum ersten Mal gehört: mit Punkte-Buchung oder (falls das Tageslimit
/// erreicht war bzw. Punkte aus sind) laut Hörstatistik. Neueste zuerst.
fn discovered_week(input: &Input) -> Vec<Song> {
    let since = input.week_start;
    let mut list: Vec<Song> = songs(input.plays, since)
        .into_iter()
        .filter_map(|(key, s)| {
            let at = match input.discovered.get(&key) {
                Some(&at) if at >= since => at,
                _ if s.first >= since && s.first >= input.known_before && s.plays_since > 0 => s.first,
                _ => return None,
            };
            Some(Song { track: s.track, at })
        })
        .collect();
    list.sort_by(|a, b| b.at.cmp(&a.at));
    list.truncate(100);
    list
}

/// Mindestens so oft gehört …
const FORGOTTEN_PLAYS: usize = 4;
/// … und so lange nicht mehr
const FORGOTTEN_DAYS: u64 = 28;

/// Früher oft gehört, seit Wochen nicht mehr (meistgehörte zuerst)
fn forgotten(input: &Input) -> Vec<Song> {
    let cutoff = input.now.saturating_sub(FORGOTTEN_DAYS * DAY);
    let mut list: Vec<SongStats> =
        songs(input.plays, 0).into_values().filter(|s| s.plays >= FORGOTTEN_PLAYS && s.last < cutoff).collect();
    list.sort_by(|a, b| b.plays.cmp(&a.plays).then(b.last.cmp(&a.last)));
    list.into_iter().take(50).map(|s| Song { track: s.track, at: s.last }).collect()
}

// --- Gespeicherter Stand ------------------------------------------------------------------

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Built {
    pub songs: Vec<Song>,
    pub updated_at: u64,
    /// Zeitraum, für den gebaut wurde (Tag bzw. Montag der Woche, Tage seit 1970)
    pub period: i64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
pub struct Saved {
    pub lists: HashMap<String, Built>,
}

#[derive(Default)]
pub struct AutoState {
    pub saved: Mutex<Saved>,
    building: AtomicBool,
}

impl AutoState {
    pub fn load(store: &crate::store::Store) -> Self {
        Self { saved: Mutex::new(store.read("auto_playlists.json")), ..Default::default() }
    }

    /// Stand einer Liste (leer, wenn noch nie gebaut)
    pub fn get(&self, id: &str) -> Built {
        self.saved.lock().unwrap().lists.get(id).cloned().unwrap_or_default()
    }
}

fn local_day(t: u64, offset: i64) -> i64 {
    (t as i64 + offset).div_euclid(DAY as i64)
}

/// Zeitraum, in dem `now` liegt
pub fn period(refresh: Refresh, now: u64, offset: i64) -> i64 {
    let day = local_day(now, offset);
    match refresh {
        Refresh::Daily => day,
        Refresh::Weekly => day - crate::story_stats::weekday(day) as i64,
    }
}

/// Muss neu gebaut werden? (Noch nie gebaut oder neuer Zeitraum)
pub fn stale(saved: &Saved, now: u64, offset: i64) -> bool {
    ALL.iter().any(|a| saved.lists.get(a.id).is_none_or(|b| b.updated_at == 0 || b.period != period(a.refresh, now, offset)))
}

/// Alle Listen aus Hörstatistik und Punkten bauen
pub fn build_all(plays: &[Play], discovered: &HashMap<String, u64>, known_before: u64, now: u64, offset: i64) -> Saved {
    let input = Input {
        plays,
        discovered,
        known_before,
        now,
        week_start: crate::points::week_start(now, offset).0,
        month_start: crate::points::month_start(now, offset).0,
    };
    let lists = ALL
        .iter()
        .map(|a| (a.id.to_string(), Built { songs: (a.rule)(&input), updated_at: now, period: period(a.refresh, now, offset) }))
        .collect();
    Saved { lists }
}

/// „Aktualisiert am 14.12.“ bzw. „Aktualisiert heute“
fn updated_text(at: u64) -> String {
    if at == 0 {
        return "Wird gerade zusammengestellt…".into();
    }
    let offset = crate::host::local_offset_ms();
    let day = local_day(at, offset);
    if day == local_day(now_ms(), offset) {
        return "Aktualisiert heute".into();
    }
    let (_, m, d) = crate::host::civil_from_days(day);
    format!("Aktualisiert am {d:02}.{m:02}.")
}

fn songs_text(n: usize) -> String {
    format!("{n} {}", if n == 1 { "Song" } else { "Songs" })
}

fn art_of(b: &Built) -> Option<String> {
    b.songs.iter().find_map(|s| s.track.artwork_url.clone())
}

fn enabled(app: &App) -> bool {
    app.settings.lock().unwrap().home_auto
}

/// Listen, die genug Songs haben (für Seitenleiste und Startseite)
fn shown(app: &App) -> Vec<(&'static AutoPlaylist, Built)> {
    if !enabled(app) {
        return Vec::new();
    }
    ALL.iter().map(|a| (a, app.auto.get(a.id))).filter(|(a, b)| b.songs.len() >= a.min_songs.max(1)).collect()
}

// --- Anzeige ------------------------------------------------------------------------------

/// Abschnitt „Automatische Playlists“ auf der Startseite
pub fn home_section(app: &Arc<App>, p: &mut PageData) {
    if !enabled(app) {
        return;
    }
    app.auto_check(false);
    let cards: Vec<CardData> = shown(app)
        .into_iter()
        .map(|(a, b)| CardData {
            title: a.name.into(),
            subtitle: format!("{} · {}", songs_text(b.songs.len()), updated_text(b.updated_at)),
            art: art_of(&b),
            round: false,
            target: Target::Open(Box::new(PageKind::Auto(a.id))),
        })
        .collect();
    if !cards.is_empty() {
        p.heading("Automatische Playlists");
        p.cards(cards);
    }
}

/// Seite einer automatischen Playlist
pub fn page(app: &Arc<App>, id: &str) -> PageData {
    let mut p = PageData::default();
    let Some(a) = find(id) else {
        p.title("Automatische Playlist");
        p.message("Diese Playlist gibt es nicht mehr.");
        return p;
    };
    if !enabled(app) {
        p.title(a.name);
        p.message("Automatische Playlists sind ausgeschaltet. Einschalten: Einstellungen → Darstellung → Abschnitte der Startseite.");
        return p;
    }
    app.auto_check(false);
    let b = app.auto.get(id);
    let n = b.songs.len();
    let mut subtitle = format!("{} · {}", a.description, updated_text(b.updated_at));
    if n >= a.min_songs {
        subtitle = format!("{} · {} · {}", a.description, songs_text(n), updated_text(b.updated_at));
    }
    p.hero("Automatische Playlist", a.name, &subtitle, art_of(&b), false);
    if n < a.min_songs {
        p.message(if b.updated_at == 0 { "Wird gerade zusammengestellt…" } else { a.empty_hint });
        p.spacer();
        return p;
    }
    p.buttons(&[
        ("play", "Abspielen", icon::PLAY),
        ("shuffle", "Zufall", icon::SHUFFLE),
        ("auto-save", "Als Playlist speichern", icon::PLAYLIST_ADD),
    ]);
    p.tracks(b.songs.into_iter().map(|s| s.track));
    p.spacer();
    p
}

/// Sortierung „Hinzugefügt“: zuletzt gehört bzw. entdeckt
pub fn added_of(app: &App, id: &str) -> HashMap<String, u64> {
    app.auto.get(id).songs.iter().map(|s| (crate::wavely::key_of(&s.track), s.at)).collect()
}

impl App {
    /// Neu bauen, wenn nötig (`force`: immer, z. B. „Neu laden“) – im Hintergrund, danach
    /// Seitenleiste und ggf. die angezeigte Seite neu zeigen
    pub fn auto_check(self: &Arc<Self>, force: bool) {
        if !enabled(self) {
            return;
        }
        let offset = crate::host::local_offset_ms();
        if !force && !stale(&self.auto.saved.lock().unwrap(), now_ms(), offset) {
            return;
        }
        if self.auto.building.swap(true, Ordering::SeqCst) {
            return;
        }
        let app = self.clone();
        self.rt.spawn_blocking(move || {
            let plays: Vec<Play> = {
                let mut plays: Vec<Play> = app.store.load_plays(0).iter().map(Play::from_value).collect();
                plays.sort_by_key(|p| p.t);
                plays
            };
            let (discovered, known_before) = {
                let l = app.points.ledger.lock().unwrap();
                let map: HashMap<String, u64> =
                    l.entries.iter().filter(|e| e.reason == crate::points::NEW_SONG).map(|e| (e.id.clone(), e.at)).collect();
                (map, l.started_at)
            };
            let saved = build_all(&plays, &discovered, known_before, now_ms(), offset);
            app.store.write("auto_playlists.json", &saved);
            *app.auto.saved.lock().unwrap() = saved;
            app.auto.building.store(false, Ordering::SeqCst);
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || {
                a.auto_sidebar();
                a.refresh_if_showing(|p| matches!(p, PageKind::Home | PageKind::Auto(_)));
            });
        });
    }

    /// Abschnitt „Automatisch“ in der Seitenleiste
    pub fn auto_sidebar(self: &Arc<Self>) {
        let (items, counts): (Vec<NavItem>, Vec<i32>) = shown(self)
            .into_iter()
            .map(|(a, b)| (NavItem { id: a.id.into(), label: a.name.into(), icon: a.icon.into() }, b.songs.len() as i32))
            .unzip();
        self.ui(move |ui| {
            use slint::{ComponentHandle, ModelRc, VecModel};
            let nav = ui.global::<Nav>();
            nav.set_auto_playlists(ModelRc::from(std::rc::Rc::new(VecModel::from(items))));
            nav.set_auto_counts(ModelRc::from(std::rc::Rc::new(VecModel::from(counts))));
        });
    }

    /// Ein- oder ausgeschaltet (Abschnitte der Startseite)
    pub fn auto_toggled(self: &Arc<Self>) {
        self.auto_sidebar();
        self.auto_check(false);
        self.refresh_if_showing(|p| matches!(p, PageKind::Auto(_)));
    }

    /// Knöpfe der Seite: „Als Playlist speichern“
    pub fn auto_action(self: &Arc<Self>, action: &str) -> bool {
        if action != "auto-save" {
            return false;
        }
        let Some(PageKind::Auto(id)) = self.current_page() else { return true };
        let Some(a) = find(id) else { return true };
        // Angezeigte Reihenfolge (auch sortiert) übernehmen
        let tracks = self.page.lock().unwrap().tracks.clone();
        if tracks.is_empty() {
            return true;
        }
        let (y, m, d) = crate::wavely::local_date();
        let name = format!("{} ({d:02}.{m:02}.{y})", a.name);
        self.playlist_create(&name, tracks);
        self.toast(&format!("Als Playlist „{name}“ gespeichert"), false);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Mittwoch, 9.12.2026 12:00 UTC
    const NOW: u64 = 1_796_817_600_000;

    fn play(id: &str, t: u64, s: u64) -> Play {
        Play {
            t,
            s,
            src: "youtube".into(),
            id: id.into(),
            title: format!("Titel {id}"),
            artist: format!("Künstler {id}"),
            album: None,
            art: None,
            d: 200.0,
        }
    }

    fn ids(list: &[Song]) -> Vec<String> {
        list.iter().map(|s| s.track.id.clone()).collect()
    }

    fn run(rule: fn(&Input) -> Vec<Song>, plays: &[Play], discovered: &HashMap<String, u64>, known_before: u64) -> Vec<Song> {
        let input = Input {
            plays,
            discovered,
            known_before,
            now: NOW,
            week_start: crate::points::week_start(NOW, 0).0,
            month_start: crate::points::month_start(NOW, 0).0,
        };
        rule(&input)
    }

    #[test]
    fn table_is_consistent() {
        let mut seen = std::collections::HashSet::new();
        for a in ALL {
            assert!(seen.insert(a.id), "doppelte ID {}", a.id);
            assert!(!a.name.is_empty() && !a.description.is_empty() && !a.empty_hint.is_empty() && !a.icon.is_empty());
            assert!(a.min_songs >= 1);
        }
        assert!(find("top-month").is_some() && find("gibt-es-nicht").is_none());
    }

    #[test]
    fn top_month_counts_only_this_month_and_real_listens() {
        let month = crate::points::month_start(NOW, 0).0;
        let plays = vec![
            play("a", month - DAY, 200), // letzter Monat
            play("a", month - DAY, 200),
            play("a", month - DAY, 200),
            play("b", month + DAY, 200),
            play("b", month + 2 * DAY, 200),
            play("c", month + DAY, 200),
            play("d", month + DAY, 12), // nur angespielt
            play("d", month + DAY, 12),
            play("d", month + DAY, 12),
        ];
        let list = run(top_month, &plays, &HashMap::new(), 0);
        assert_eq!(ids(&list), ["b", "c"]);
    }

    #[test]
    fn top_month_limits_to_50() {
        let month = crate::points::month_start(NOW, 0).0;
        let plays: Vec<Play> = (0..80).map(|i| play(&format!("s{i}"), month + 1000 + i, 100 + i)).collect();
        let list = run(top_month, &plays, &HashMap::new(), 0);
        assert_eq!(list.len(), 50);
        // Gleich oft gehört: länger gehört zuerst
        assert_eq!(list[0].track.id, "s79");
    }

    #[test]
    fn same_song_from_two_sources_counts_once() {
        let month = crate::points::month_start(NOW, 0).0;
        let mut yt = play("x", month + DAY, 200);
        yt.title = "Song".into();
        yt.artist = "Band".into();
        let mut sp = yt.clone();
        sp.src = "spotify".into();
        sp.id = "sp1".into();
        sp.t += 1000;
        let list = run(top_month, &[yt, sp], &HashMap::new(), 0);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].track.source, "spotify", "jüngster Eintrag gibt die Quelle vor");
    }

    #[test]
    fn discovered_this_week() {
        let week = crate::points::week_start(NOW, 0).0;
        let plays = vec![
            play("alt", week - 10 * DAY, 200),
            play("alt", week + DAY, 200), // schon früher gehört
            play("neu", week + 1000, 200),
            play("neu2", week + 2000, 200),
            play("kurz", week + 3000, 5), // nur angespielt
            play("limit", week + 4000, 200),
        ];
        let mut discovered = HashMap::new();
        // Punkte-Buchung für „neu“, auf einem anderen Gerät früher in der Woche
        discovered.insert(song_key(&plays[2].track()), week + 500);
        // Buchung aus der Vorwoche zählt nicht
        discovered.insert(song_key(&plays[0].track()), week - 10 * DAY);
        let list = run(discovered_week, &plays, &discovered, 0);
        assert_eq!(ids(&list), ["limit", "neu2", "neu"]);
        assert_eq!(list[2].at, week + 500);
        // Vor Beginn der Punkte Gehörtes gilt als bekannt (außer mit Buchung)
        let list = run(discovered_week, &plays, &discovered, week + 3500);
        assert_eq!(ids(&list), ["limit", "neu"]);
    }

    #[test]
    fn forgotten_needs_many_old_plays() {
        let old = NOW - 60 * DAY;
        let mut plays = Vec::new();
        for i in 0..6 {
            plays.push(play("vergessen", old + i, 200));
            plays.push(play("aktuell", old + i, 200));
        }
        for i in 0..2 {
            plays.push(play("selten", old + i, 200));
        }
        for i in 0..4 {
            plays.push(play("oft-vergessen", old - DAY + i, 200));
            plays.push(play("oft-vergessen", old - DAY + i, 200));
        }
        plays.push(play("aktuell", NOW - DAY, 200));
        plays.sort_by_key(|p| p.t);
        let list = run(forgotten, &plays, &HashMap::new(), 0);
        assert_eq!(ids(&list), ["oft-vergessen", "vergessen"]);
    }

    #[test]
    fn rebuild_when_period_changes() {
        let saved = build_all(&[], &HashMap::new(), 0, NOW, 0);
        assert!(!stale(&saved, NOW, 0));
        assert!(!stale(&saved, NOW + 60_000, 0));
        // Nächster Tag: Tageslisten neu
        assert!(stale(&saved, NOW + DAY, 0));
        assert!(stale(&Saved::default(), NOW, 0));
        // Wochenrhythmus: Montag der Woche
        let monday = crate::points::week_start(NOW, 0).1;
        assert_eq!(period(Refresh::Weekly, NOW, 0), monday);
        assert_eq!(period(Refresh::Weekly, NOW + 2 * DAY, 0), monday);
        assert_eq!(period(Refresh::Weekly, NOW + 5 * DAY, 0), monday + 7);
    }
}
