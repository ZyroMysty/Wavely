//! Startseite, persönlicher Teil: Stimmungs-Knöpfe, „Weiterhören“ (mit Stelle), Tagesmixe und
//! „Neu von deinen Künstlern“. Angezeigt wird sofort, was gespeichert ist (`recent.json`,
//! `daily_mixes.json`, `new_releases.json`); was das Netz braucht, lädt im Hintergrund (wie die
//! Charts) und baut die Startseite danach neu auf.

use std::{
    collections::{HashMap, HashSet},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};

use futures::StreamExt;
use rand::seq::SliceRandom;
use serde::{Deserialize, Serialize};

use crate::{
    icon,
    nav::PageKind,
    pages::{CardData, PageData, RowData, Target},
    player::Track,
    services::{spotify, ytm},
    store::{self, now_ms},
    wavely::{first_artist, key_of, local_date},
    App,
};

const DAY_MS: u64 = 24 * 60 * 60 * 1000;
/// Höchstens so viele Kacheln unter „Weiterhören“
const MAX_TILES: usize = 8;
/// So viele Playlists/Alben/Radios merken
const MAX_RECENT: usize = 10;
/// Neuerscheinungen: so viele Tage zurück
const RELEASE_DAYS: u64 = 28;
/// Neuerscheinungen höchstens so oft neu suchen
const RELEASES_EVERY_MS: u64 = 6 * 60 * 60 * 1000;
/// Nach einem Fehlschlag (z. B. kein Internet) frühestens dann wieder versuchen
const RETRY_AFTER: Duration = Duration::from_secs(10 * 60);

/// Stimmungs-Knöpfe: (Kennung, Name, Wörter im Namen der YouTube-Music-Stimmung, Wörter in eigenen Songs)
pub const MOODS: &[(&str, &str, &[&str], &[&str])] = &[
    ("fokus", "Fokus", &["konzentration", "fokus", "focus", "lernen"], &["lofi", "lo-fi", "piano", "instrumental", "study", "ambient", "klavier"]),
    ("sport", "Sport", &["sport", "workout", "training", "fitness"], &["workout", "gym", "hardstyle", "edm"]),
    ("chill", "Chill", &["chill", "entspann", "relax"], &["chill", "lofi", "lo-fi", "acoustic", "akustik"]),
    ("party", "Party", &["party"], &["party", "remix", "dance", "club"]),
    ("schlaf", "Einschlafen", &["schlaf", "sleep"], &["sleep", "schlaf", "lullaby", "ambient"]),
];

/// Abschnitte der Startseite, die man abschalten kann
const SECTIONS: &[(&str, &str)] = &[
    ("continue", "Weiterhören"),
    ("mixes", "Tagesmixe"),
    ("releases", "Neu von deinen Künstlern"),
    ("auto", "Automatische Playlists"),
];

fn section_on(s: &store::Settings, id: &str) -> bool {
    match id {
        "continue" => s.home_continue,
        "mixes" => s.home_mixes,
        "releases" => s.home_releases,
        "auto" => s.home_auto,
        _ => false,
    }
}

/// Einstellungen: gezeigte Abschnitte als kurzer Text
pub fn sections_summary(s: &store::Settings) -> String {
    let on: Vec<&str> = SECTIONS.iter().filter(|(id, _)| section_on(s, id)).map(|(_, name)| *name).collect();
    if on.is_empty() { "Keine – nur Charts und deine Playlists".into() } else { on.join(", ") }
}

/// Einstellungen: gezeigte Stimmungs-Knöpfe als kurzer Text
pub fn moods_summary(s: &store::Settings) -> String {
    let on: Vec<&str> = MOODS.iter().filter(|m| s.home_moods.iter().any(|x| x == m.0)).map(|m| m.1).collect();
    if on.is_empty() { "Ausgeblendet".into() } else { on.join(", ") }
}

/// Zuletzt gehörte Playlist, Album, Künstler, Radio, Mix oder Stimmung – mit Warteschlange und Stelle
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct RecentContext {
    pub key: String,
    pub title: String,
    pub subtitle: String,
    pub art: Option<String>,
    pub queue: Vec<Track>,
    pub index: usize,
    pub position: f64,
    pub played_at: u64,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct DailyMix {
    pub title: String,
    pub subtitle: String,
    pub art: Option<String>,
    pub tracks: Vec<Track>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct DailyMixes {
    /// Tag, für den die Mixe gemischt wurden („JJJJ-MM-TT“, Ortszeit)
    pub day: String,
    pub mixes: Vec<DailyMix>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Release {
    /// "youtube" | "spotify"
    pub source: String,
    pub id: String,
    pub title: String,
    pub artist: String,
    pub art: Option<String>,
    pub single: bool,
    /// Erscheinungstag (Unix-ms)
    pub date: u64,
    /// Wann Wavely sie zum ersten Mal gefunden hat (für den Punkt in der Seitenleiste)
    pub found: u64,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Releases {
    pub checked_at: u64,
    /// Bis dahin auf der Startseite gesehen
    pub seen_at: u64,
    pub items: Vec<Release>,
    /// Schon nachgeschlagene YouTube-Alben → Erscheinungstag (0 = unbekannt), damit jedes nur einmal geprüft wird
    pub dates: HashMap<String, u64>,
}

#[derive(Default)]
pub struct HomeState {
    pub recent: Mutex<Vec<RecentContext>>,
    /// Kontext der laufenden Warteschlange (Schlüssel in `recent`)
    pub context: Mutex<Option<String>>,
    /// Letztes Speichern von `recent.json`: Song-Index und Zeitpunkt
    last_write: Mutex<Option<(usize, Instant)>>,
    pub mixes: Mutex<DailyMixes>,
    mixes_loading: AtomicBool,
    mixes_tried: Mutex<Option<Instant>>,
    pub releases: Mutex<Releases>,
    releases_loading: AtomicBool,
    releases_tried: Mutex<Option<Instant>>,
    /// Stimmung → ID bei YouTube Music
    moods: Mutex<HashMap<String, String>>,
    /// Stelle des zuletzt geklickten Knopfs (links, unter ihm, Oberkante); dort öffnen Auswahl-Menüs
    pub menu_at: Mutex<(f32, f32, f32)>,
}

impl HomeState {
    pub fn load(store: &store::Store) -> Self {
        Self {
            recent: Mutex::new(store.read("recent.json")),
            mixes: Mutex::new(store.read("daily_mixes.json")),
            releases: Mutex::new(store.read("new_releases.json")),
            ..Default::default()
        }
    }
}

fn today() -> String {
    let (y, m, d) = local_date();
    format!("{y:04}-{m:02}-{d:02}")
}

/// Hintergrund-Aufgabe nur starten, wenn keine läuft und der letzte Versuch lange genug her ist
fn may_start(loading: &AtomicBool, tried: &Mutex<Option<Instant>>) -> bool {
    let mut tried = tried.lock().unwrap();
    if tried.is_some_and(|t| t.elapsed() < RETRY_AFTER) || loading.swap(true, Ordering::SeqCst) {
        return false;
    }
    *tried = Some(Instant::now());
    true
}

/// Setzt „lädt gerade“ zurück – auch wenn die Aufgabe abbricht (rustypipe kann ohne Internet abstürzen)
struct Loading<'a>(&'a AtomicBool);

impl Drop for Loading<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::SeqCst);
    }
}

fn refresh_home(app: &Arc<App>) {
    let a = app.clone();
    let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, PageKind::Home)));
}

/// „ALBUM“ → „Album“, „WAVELY-PLAYLIST“ → „Wavely-Playlist“
fn nice_label(label: &str) -> String {
    label
        .to_lowercase()
        .split('-')
        .map(|part| {
            let mut c = part.chars();
            c.next().map(|f| f.to_uppercase().chain(c).collect::<String>()).unwrap_or_default()
        })
        .collect::<Vec<_>>()
        .join("-")
}

/// Abwechselnd ein bekannter Song und `per` neue
fn interleave(known: Vec<Track>, fresh: Vec<Track>, per: usize) -> Vec<Track> {
    let mut out = Vec::with_capacity(known.len() + fresh.len());
    let (mut k, mut f) = (known.into_iter(), fresh.into_iter());
    loop {
        let mut any = false;
        if let Some(t) = k.next() {
            out.push(t);
            any = true;
        }
        for _ in 0..per {
            if let Some(t) = f.next() {
                out.push(t);
                any = true;
            }
        }
        if !any {
            return out;
        }
    }
}

/// Denselben Künstler möglichst nicht zweimal hintereinander (sucht ein paar Songs weiter vorn Ersatz)
fn spread(mut tracks: Vec<Track>) -> Vec<Track> {
    for i in 1..tracks.len() {
        let previous = first_artist(&tracks[i - 1]).to_lowercase();
        if first_artist(&tracks[i]).to_lowercase() != previous {
            continue;
        }
        if let Some(j) = (i + 1..tracks.len().min(i + 8)).find(|&j| first_artist(&tracks[j]).to_lowercase() != previous) {
            let t = tracks.remove(j);
            tracks.insert(i, t);
        }
    }
    tracks
}

/// Eigene Songs mit Punkten (meiste zuerst): Verlauf, Likes und Wavely-Playlists
fn own_songs(app: &App) -> Vec<(Track, f32)> {
    let history = app.history.lock().unwrap().clone();
    let liked = app.liked.lock().unwrap().clone();
    let now = now_ms();
    let mut songs: HashMap<String, (Track, f32)> = HashMap::new();
    for e in &history {
        let weight = if now.saturating_sub(e.played_at) < 30 * DAY_MS { 1.0 } else { 0.5 };
        songs.entry(key_of(&e.track)).or_insert((e.track.clone(), 0.0)).1 += weight;
    }
    for p in app.playlists.lock().unwrap().list.iter() {
        for i in &p.items {
            songs.entry(key_of(&i.track)).or_insert((i.track.clone(), 0.0)).1 += 0.5;
        }
    }
    let mut songs: Vec<(Track, f32)> = songs
        .into_values()
        .map(|(t, score)| {
            let bonus = if t.source == "youtube" && liked.contains(&t.id) { 3.0 } else { 0.0 };
            (t, score + bonus)
        })
        .collect();
    songs.sort_by(|a, b| b.1.total_cmp(&a.1));
    songs
}

// --- Oben: Stimmungen und Weiterhören ----------------------------------------

/// Stimmungs-Knöpfe und „Weiterhören“ (ganz oben auf der Startseite)
pub fn top_sections(app: &Arc<App>, p: &mut PageData) {
    let s = app.settings.lock().unwrap().clone();
    if s.module_on("youtube") {
        let chips: Vec<CardData> = MOODS
            .iter()
            .filter(|m| s.home_moods.iter().any(|x| x == m.0))
            .map(|m| CardData {
                title: m.1.into(),
                subtitle: String::new(),
                art: None,
                round: false,
                target: Target::Action(format!("mood:{}", m.0)),
            })
            .collect();
        if !chips.is_empty() {
            let mut chips = chips;
            // Kleiner Knopf am Ende: Auswahl der Stimmungen direkt hier ändern
            chips.push(CardData {
                title: "Anpassen".into(),
                subtitle: icon::EDIT.into(),
                art: None,
                round: false,
                target: Target::Action("home-moods".into()),
            });
            p.rows.push(RowData { kind: "buttons", cards: chips, ..Default::default() });
        }
    }
    if s.home_continue {
        let tiles = continue_tiles(app, p);
        if !tiles.is_empty() {
            p.heading("Weiterhören");
            p.cards(tiles);
        }
    }
}

fn continue_tiles(app: &Arc<App>, p: &mut PageData) -> Vec<CardData> {
    let context = app.home.context.lock().unwrap().clone();
    let (current, position) = {
        let s = app.state.lock().unwrap();
        (s.current().cloned(), s.position)
    };
    let recent = app.home.recent.lock().unwrap().clone();
    let mut tiles = Vec::new();
    let mut shown = HashSet::new();
    // Letzter Song mit Stelle – außer er gehört zum zuletzt gehörten Kontext (dessen Kachel macht dasselbe)
    let in_context = context.as_ref().is_some_and(|k| recent.first().is_some_and(|c| &c.key == k));
    if let Some(t) = current.as_ref().filter(|_| !in_context) {
        let subtitle = if position >= 5.0 {
            format!("Weiter bei {}", crate::format_time(position))
        } else {
            t.artist.clone().unwrap_or_default()
        };
        tiles.push(CardData {
            title: t.title.clone(),
            subtitle,
            art: t.artwork_url.clone(),
            round: false,
            target: Target::Action("continue:song".into()),
        });
        shown.insert(key_of(t));
    }
    for (i, c) in recent.iter().enumerate() {
        if tiles.len() >= MAX_TILES {
            break;
        }
        let Some(t) = c.queue.get(c.index) else { continue };
        shown.insert(key_of(t));
        tiles.push(CardData {
            title: c.title.clone(),
            subtitle: format!("{} · {}", c.subtitle, t.title),
            art: c.art.clone().or_else(|| t.artwork_url.clone()),
            round: false,
            target: Target::Continue { index: i, page: app.context_page(&c.key).map(Box::new) },
        });
    }
    // Rest: zuletzt gehörte Songs
    let start = p.tracks.len();
    let mut songs = Vec::new();
    for e in app.history.lock().unwrap().iter() {
        if tiles.len() + songs.len() >= MAX_TILES {
            break;
        }
        if shown.insert(key_of(&e.track)) {
            songs.push(e.track.clone());
        }
    }
    for (n, t) in songs.iter().enumerate() {
        tiles.push(CardData {
            title: t.title.clone(),
            subtitle: t.artist.clone().unwrap_or_default(),
            art: t.artwork_url.clone(),
            round: false,
            target: Target::Track(start + n),
        });
    }
    p.tracks.extend(songs);
    tiles
}

// --- Weiter unten: Tagesmixe und Neuerscheinungen -----------------------------

pub fn more_sections(app: &Arc<App>, p: &mut PageData) {
    let s = app.settings.lock().unwrap().clone();
    if !s.module_on("youtube") {
        return;
    }
    if s.home_mixes {
        let mixes = app.home.mixes.lock().unwrap().clone();
        if mixes.day != today() {
            load_mixes(app);
        }
        if !mixes.mixes.is_empty() {
            p.heading("Deine Tagesmixe");
            p.cards(
                mixes
                    .mixes
                    .iter()
                    .enumerate()
                    .map(|(i, m)| CardData {
                        title: m.title.clone(),
                        subtitle: m.subtitle.clone(),
                        art: m.art.clone(),
                        round: false,
                        target: Target::Open(Box::new(PageKind::HomeMix(i))),
                    })
                    .collect(),
            );
        } else if app.home.mixes_loading.load(Ordering::SeqCst) {
            p.heading("Deine Tagesmixe");
            p.message("Deine Tagesmixe werden gemischt…");
        }
    }
    if s.home_releases {
        let releases = app.home.releases.lock().unwrap().clone();
        let now = now_ms();
        if now.saturating_sub(releases.checked_at) > RELEASES_EVERY_MS {
            load_releases(app);
        }
        let cutoff = now.saturating_sub(RELEASE_DAYS * DAY_MS);
        let cards: Vec<CardData> = releases.items.iter().filter(|r| r.date >= cutoff).map(release_card).collect();
        if !cards.is_empty() {
            p.heading("Neu von deinen Künstlern");
            p.cards(cards);
            // Gesehen: Punkt in der Seitenleiste weg
            if releases.items.iter().any(|r| r.found > releases.seen_at) {
                let data = {
                    let mut r = app.home.releases.lock().unwrap();
                    r.seen_at = now;
                    r.clone()
                };
                app.store.write("new_releases.json", &data);
            }
        }
        app.set_home_dot(false);
    }
}

fn release_card(r: &Release) -> CardData {
    let days = now_ms().saturating_sub(r.date) / DAY_MS;
    let when = match days {
        0 => "Heute".to_string(),
        1 => "Gestern".to_string(),
        n => format!("Vor {n} Tagen"),
    };
    let kind = if r.single { "Single" } else { "Album" };
    let target = if r.source == "spotify" {
        Target::Open(Box::new(PageKind::Sp(crate::spotify_view::SpPage::Collection {
            kind: "album".into(),
            id: r.id.clone(),
            title: r.title.clone(),
            art: r.art.clone(),
        })))
    } else {
        Target::Collection { kind: "album".into(), id: r.id.clone(), title: r.title.clone(), art: r.art.clone() }
    };
    CardData { title: r.title.clone(), subtitle: format!("{} · {kind} · {when}", r.artist), art: r.art.clone(), round: false, target }
}

/// Seite eines Tagesmixes
pub fn mix_page(app: &Arc<App>, index: usize) -> PageData {
    let mut p = PageData::default();
    let mix = app.home.mixes.lock().unwrap().mixes.get(index).cloned();
    let Some(mix) = mix else {
        p.title("Tagesmix");
        p.message("Diesen Mix gibt es nicht mehr – auf der Startseite warten neue.");
        return p;
    };
    let n = mix.tracks.len();
    p.hero("Tagesmix", &mix.title, &format!("{} · {n} Songs · heute neu gemischt", mix.subtitle), mix.art.clone(), false);
    p.buttons(&[
        ("play", "Abspielen", icon::PLAY),
        ("shuffle", "Zufall", icon::SHUFFLE),
        ("mix-save", "Mix speichern", icon::PLAYLIST_ADD),
    ]);
    p.tracks(mix.tracks);
    p.spacer();
    p
}

// --- Tagesmixe mischen --------------------------------------------------------

fn load_mixes(app: &Arc<App>) {
    if !may_start(&app.home.mixes_loading, &app.home.mixes_tried) {
        return;
    }
    let app = app.clone();
    app.rt.clone().spawn(async move {
        let loading = Loading(&app.home.mixes_loading);
        let day = today();
        if let Some(mixes) = build_mixes(&app).await {
            let data = DailyMixes { day, mixes };
            app.store.write("daily_mixes.json", &data);
            *app.home.mixes.lock().unwrap() = data;
            *app.home.mixes_tried.lock().unwrap() = None;
        }
        drop(loading);
        refresh_home(&app);
    });
}

/// 2–3 Mixe aus je ein paar deiner Künstler: bekannte Lieblingssongs plus neue Songs aus dem
/// YouTube-Music-Radio dieser Songs. `None`: YouTube nicht erreichbar (alten Stand behalten).
async fn build_mixes(app: &Arc<App>) -> Option<Vec<DailyMix>> {
    let songs = own_songs(app);
    // Künstler mit Punkten und ihren Songs (Songs bleiben nach Punkten sortiert)
    let mut by_artist: HashMap<String, (String, f32, Vec<usize>)> = HashMap::new();
    for (i, (t, score)) in songs.iter().enumerate() {
        let name = first_artist(t);
        if name.is_empty() {
            continue;
        }
        let e = by_artist.entry(name.to_lowercase()).or_insert((name, 0.0, Vec::new()));
        e.1 += score;
        e.2.push(i);
    }
    let mut artists: Vec<(String, f32, Vec<usize>)> = by_artist.into_values().filter(|a| a.1 >= 1.5).collect();
    artists.sort_by(|a, b| b.1.total_cmp(&a.1));
    if artists.is_empty() {
        return Some(Vec::new());
    }
    let count = match artists.len() {
        1..=2 => 1,
        3..=5 => 2,
        _ => 3,
    };
    let hide = app.hide_ai();
    // Alle eigenen Songs gelten als bekannt; neue Songs kommen in jedem Mix nur einmal vor
    let mut used: HashSet<String> = songs.iter().map(|(t, _)| key_of(t)).collect();
    let (mut tried, mut reached) = (false, false);
    let mut mixes = Vec::new();
    for g in 0..count {
        // Künstler reihum verteilen: jeder Mix bekommt beliebte und weniger gehörte
        let group: Vec<&(String, f32, Vec<usize>)> = artists.iter().skip(g).step_by(count).take(3).collect();
        let mut known: Vec<Track> = group.iter().flat_map(|a| a.2.iter().take(10).map(|&i| songs[i].0.clone())).collect();
        known.truncate(30);
        known.shuffle(&mut rand::rng());
        known.truncate(18);
        // Startpunkte fürs Radio: der beliebteste YouTube-Song je Künstler
        let seeds: Vec<Track> =
            group.iter().filter_map(|a| a.2.iter().map(|&i| &songs[i].0).find(|t| t.source == "youtube").cloned()).collect();
        let mut fresh = Vec::new();
        for seed in seeds {
            tried = true;
            let Ok(radio) = ytm::ytm_radio(&app.ytm, seed.id.clone()).await else { continue };
            reached = true;
            let radio: Vec<_> = radio.into_iter().filter(|t| !used.contains(&format!("youtube:{}", t.id))).take(25).collect();
            let radio = if hide { ytm::hide_ai(&app.ytm, radio).await } else { radio };
            for t in radio {
                if used.insert(format!("youtube:{}", t.id)) {
                    fresh.push(Track::from(t));
                }
            }
        }
        // Neue Songs: höchstens 4 je Künstler, damit der Mix abwechslungsreich bleibt
        fresh.shuffle(&mut rand::rng());
        let mut per_artist: HashMap<String, usize> = HashMap::new();
        fresh.retain(|t| {
            let n = per_artist.entry(first_artist(t).to_lowercase()).or_default();
            *n += 1;
            *n <= 4
        });
        fresh.truncate(50 - known.len());
        if known.len() + fresh.len() < 10 {
            continue;
        }
        let names: Vec<&str> = group.iter().map(|a| a.0.as_str()).collect();
        let subtitle = match names.as_slice() {
            [a] => format!("Mit {a}"),
            [a, b] => format!("Mit {a} und {b}"),
            [a, b, ..] => format!("Mit {a}, {b} und mehr"),
            [] => String::new(),
        };
        let art = group.first().and_then(|a| a.2.iter().find_map(|&i| songs[i].0.artwork_url.clone()));
        mixes.push(DailyMix {
            title: format!("Tagesmix {}", mixes.len() + 1),
            subtitle,
            art,
            tracks: spread(interleave(known, fresh, 2)),
        });
    }
    if tried && !reached {
        return None;
    }
    Some(mixes)
}

// --- Neu von deinen Künstlern -------------------------------------------------

fn load_releases(app: &Arc<App>) {
    if !may_start(&app.home.releases_loading, &app.home.releases_tried) {
        return;
    }
    let app = app.clone();
    app.rt.clone().spawn(async move {
        let loading = Loading(&app.home.releases_loading);
        if let Some(data) = build_releases(&app).await {
            app.store.write("new_releases.json", &data);
            let dot = data.items.iter().any(|r| r.found > data.seen_at);
            *app.home.releases.lock().unwrap() = data;
            *app.home.releases_tried.lock().unwrap() = None;
            app.set_home_dot(dot);
        }
        drop(loading);
        refresh_home(&app);
    });
}

fn normalized(text: &str) -> String {
    text.to_lowercase().chars().filter(|c| c.is_alphanumeric()).collect()
}

/// Alben und Singles der Künstler, die du oft hörst, aus den letzten Wochen (neueste zuerst)
async fn build_releases(app: &Arc<App>) -> Option<Releases> {
    let mut data = app.home.releases.lock().unwrap().clone();
    let previous: HashMap<String, u64> = data.items.iter().map(|r| (r.id.clone(), r.found)).collect();
    // Künstler-IDs nach Punkten
    let (mut yt, mut sp): (HashMap<String, f32>, HashMap<String, f32>) = Default::default();
    for (t, score) in own_songs(app) {
        let Some(id) = t.artists.first().and_then(|a| a.id.clone()) else { continue };
        match t.source.as_str() {
            "youtube" if id.starts_with("UC") => *yt.entry(id).or_default() += score,
            "spotify" => *sp.entry(id).or_default() += score,
            _ => {}
        }
    }
    let top = |m: HashMap<String, f32>, n: usize| {
        let mut v: Vec<(String, f32)> = m.into_iter().filter(|(_, s)| *s >= 1.5).collect();
        v.sort_by(|a, b| b.1.total_cmp(&a.1));
        v.into_iter().take(n).map(|(id, _)| id).collect::<Vec<_>>()
    };
    let (yt, sp) = (top(yt, 12), top(sp, 8));
    let now = now_ms();
    let cutoff = now.saturating_sub(RELEASE_DAYS * DAY_MS);
    let (year, month, _) = local_date();
    // Im Januar zählt auch noch Dezember
    let min_year = if month == 1 { year - 1 } else { year };
    let mut reached = yt.is_empty() && sp.is_empty();
    let mut found = Vec::new();

    // YouTube Music: Kandidaten aus diesem Jahr, genaues Datum einmal nachschlagen
    let lists: Vec<_> = futures::stream::iter(yt)
        .map(|id| {
            let app = app.clone();
            async move { ytm::ytm_artist_releases(&app.ytm, &id).await }
        })
        .buffered(3)
        .collect()
        .await;
    let mut candidates: Vec<ytm::YtRelease> = Vec::new();
    for list in lists.into_iter().flatten() {
        reached = true;
        for r in list {
            if r.year.is_some_and(|y| y >= min_year) && !candidates.iter().any(|c| c.id == r.id) {
                candidates.push(r);
            }
        }
    }
    let unknown: Vec<String> = candidates.iter().filter(|r| !data.dates.contains_key(&r.id)).map(|r| r.id.clone()).collect();
    let looked: Vec<(String, Option<u64>)> = futures::stream::iter(unknown)
        .map(|id| {
            let app = app.clone();
            async move {
                let date = ytm::ytm_release_date(&app.ytm, &id).await;
                (id, date)
            }
        })
        .buffered(3)
        .collect()
        .await;
    for (id, date) in looked {
        data.dates.insert(id, date.unwrap_or(0));
    }
    // Nur Alben behalten, die noch auf den Künstlerseiten stehen
    data.dates.retain(|id, _| candidates.iter().any(|c| &c.id == id));
    for r in candidates {
        let date = data.dates.get(&r.id).copied().unwrap_or(0);
        if date >= cutoff && date <= now + DAY_MS {
            found.push(Release {
                source: "youtube".into(),
                found: previous.get(&r.id).copied().unwrap_or(now),
                id: r.id,
                title: r.title,
                artist: r.artist,
                art: r.artwork_url,
                single: r.single,
                date,
            });
        }
    }

    // Spotify (falls angemeldet): Spotify kennt den Erscheinungstag direkt
    if !sp.is_empty() && spotify::spotify_status(&app.spotify).await.unwrap_or(false) {
        let lists: Vec<_> = futures::stream::iter(sp)
            .map(|id| {
                let app = app.clone();
                async move { spotify::spotify_artist_releases(&app.spotify, &id).await }
            })
            .buffered(3)
            .collect()
            .await;
        for list in lists.into_iter().flatten() {
            reached = true;
            for (id, title, artist, art, date, single) in list {
                let Some(date) = ytm::parse_date_ms(&date) else { continue };
                if date >= cutoff && date <= now + DAY_MS && !found.iter().any(|r: &Release| r.id == id) {
                    found.push(Release { source: "spotify".into(), found: previous.get(&id).copied().unwrap_or(now), id, title, artist, art, single, date });
                }
            }
        }
    }
    if !reached {
        return None;
    }
    // Auf beiden Diensten: nur einmal zeigen (YouTube zuerst gefunden)
    let mut seen = HashSet::new();
    found.retain(|r| seen.insert(format!("{}|{}", normalized(&r.title), normalized(r.artist.split(',').next().unwrap_or("")))));
    found.sort_by(|a, b| b.date.cmp(&a.date));
    found.truncate(20);
    data.items = found;
    data.checked_at = now;
    Some(data)
}

// --- Stimmungen -----------------------------------------------------------------

/// Songs zu einer Stimmung: Playlists von YouTube Music, gemischt mit passenden eigenen Songs
async fn mood_mix(app: &Arc<App>, mood: &(&str, &str, &[&str], &[&str])) -> Result<Vec<Track>, String> {
    let cached = app.home.moods.lock().unwrap().get(mood.0).cloned();
    let genre = match cached {
        Some(id) => id,
        None => {
            let list = ytm::ytm_moods(&app.ytm).await?;
            let matches = |name: &str| {
                let name = name.to_lowercase();
                mood.2.iter().any(|w| name.contains(w))
            };
            let id = list
                .iter()
                .find(|(_, name, is_mood)| *is_mood && matches(name))
                .or_else(|| list.iter().find(|(_, name, _)| matches(name)))
                .map(|(id, _, _)| id.clone())
                .ok_or("YouTube Music hat dazu gerade keine Musik")?;
            app.home.moods.lock().unwrap().insert(mood.0.to_string(), id.clone());
            id
        }
    };
    let mut tracks = ytm::ytm_mood_tracks(&app.ytm, &genre, 3).await?;
    let mut ids = HashSet::new();
    tracks.retain(|t| ids.insert(t.id.clone()));
    tracks.shuffle(&mut rand::rng());
    tracks.truncate(60);
    if app.hide_ai() {
        tracks = ytm::hide_ai(&app.ytm, tracks).await;
    }
    // Eigene Songs: von Künstlern aus der Stimmung oder mit passenden Wörtern im Titel
    let artists: HashSet<String> = tracks.iter().flat_map(|t| t.artists.iter().map(|a| a.name.to_lowercase())).collect();
    let mut own: Vec<Track> = own_songs(app)
        .into_iter()
        .map(|(t, _)| t)
        .filter(|t| {
            let text = format!("{} {}", t.title, t.album.clone().unwrap_or_default()).to_lowercase();
            artists.contains(&first_artist(t).to_lowercase()) || mood.3.iter().any(|w| text.contains(w))
        })
        .take(30)
        .collect();
    own.shuffle(&mut rand::rng());
    own.truncate(12);
    let own_keys: HashSet<String> = own.iter().map(key_of).collect();
    let fresh: Vec<Track> =
        tracks.into_iter().map(Track::from).filter(|t| !own_keys.contains(&key_of(t))).take(50 - own.len()).collect();
    Ok(spread(interleave(own, fresh, 3)))
}

impl App {
    /// Punkt an „Startseite“ in der Seitenleiste (neue Neuerscheinungen)
    pub fn set_home_dot(self: &Arc<Self>, on: bool) {
        self.ui(move |ui| ui.global::<crate::Nav>().set_home_dot(on));
    }

    /// Knöpfe und Kacheln der Startseite
    pub fn home_action(self: &Arc<Self>, action: &str) -> bool {
        if action == "continue:song" {
            if !self.state.lock().unwrap().playing {
                self.toggle_play();
            }
            return true;
        }
        if let Some(id) = action.strip_prefix("mood:") {
            self.play_mood(id);
            return true;
        }
        if action == "home-sections" || action == "home-moods" {
            self.open_home_menu(action == "home-moods");
            return true;
        }
        if action == "mix-save" {
            self.save_mix();
            return true;
        }
        false
    }

    /// Menü mit Häkchen: Abschnitte bzw. Stimmungs-Knöpfe
    fn open_home_menu(self: &Arc<Self>, moods: bool) {
        let s = self.settings.lock().unwrap().clone();
        let check = |on: bool| if on { icon::CHECK } else { "" };
        let entries: Vec<(String, String, &'static str)> = if moods {
            MOODS
                .iter()
                .map(|m| (format!("home-mood:{}", m.0), m.1.to_string(), check(s.home_moods.iter().any(|x| x == m.0))))
                .collect()
        } else {
            SECTIONS.iter().map(|(id, name)| (format!("home-section:{id}"), name.to_string(), check(section_on(&s, id)))).collect()
        };
        let (x, y, top) = *self.home.menu_at.lock().unwrap();
        self.simple_menu_at(entries, x, y, top);
    }

    /// Klick im Auswahl-Menü: umschalten, Menü bleibt offen
    pub fn home_menu_pick(self: &Arc<Self>, id: &str) -> bool {
        let moods = if let Some(mood) = id.strip_prefix("home-mood:") {
            let mut s = self.settings.lock().unwrap();
            if s.home_moods.iter().any(|m| m == mood) {
                s.home_moods.retain(|m| m != mood);
            } else {
                s.home_moods.push(mood.to_string());
            }
            true
        } else if let Some(section) = id.strip_prefix("home-section:") {
            let mut s = self.settings.lock().unwrap();
            match section {
                "continue" => s.home_continue = !s.home_continue,
                "mixes" => s.home_mixes = !s.home_mixes,
                "releases" => s.home_releases = !s.home_releases,
                "auto" => s.home_auto = !s.home_auto,
                _ => return false,
            }
            false
        } else {
            return false;
        };
        self.save_settings();
        self.open_home_menu(moods);
        self.settings_changed();
        if id == "home-section:auto" {
            self.auto_toggled();
        }
        refresh_home(self);
        true
    }

    /// Gerade von der angezeigten Seite (Playlist, Album, Künstler, Mix …) abgespielt: merken
    pub fn remember_page_context(self: &Arc<Self>) {
        let Some(page) = self.current_page() else { return };
        if matches!(page, PageKind::Home | PageKind::Settings | PageKind::Recap | PageKind::Local | PageKind::Offline) {
            return;
        }
        let hero = {
            let p = self.page.lock().unwrap();
            p.rows.iter().find(|r| r.kind == "hero").map(|h| (h.text.clone(), h.label.clone(), h.art.clone()))
        };
        let Some((title, label, art)) = hero else { return };
        self.remember_context(format!("{page:?}"), title, nice_label(&label), art);
    }

    /// Ausschnitt der Warteschlange für „Weiterhören“: Songs, laufender darin, Stelle
    fn recent_queue(&self) -> Option<(Vec<Track>, usize, f64)> {
        let s = self.state.lock().unwrap();
        let i = s.index?;
        let start = i.saturating_sub(20);
        Some((s.queue.iter().skip(start).take(150).cloned().collect(), i - start, s.position))
    }

    /// In die laufende Playlist kamen Songs dazu: auch bei „Weiterhören“
    pub fn recent_follow(&self) {
        let (Some(key), Some((queue, index, _))) = (self.home.context.lock().unwrap().clone(), self.recent_queue()) else { return };
        if let Some(c) = self.home.recent.lock().unwrap().iter_mut().find(|c| c.key == key) {
            c.queue = queue;
            c.index = index;
        }
        self.save_recent(index);
    }

    /// Laufende Warteschlange als zuletzt gehört merken (Startseite „Weiterhören“)
    pub fn remember_context(self: &Arc<Self>, key: String, title: String, subtitle: String, art: Option<String>) {
        let Some((queue, index, position)) = self.recent_queue() else { return };
        if queue.is_empty() {
            return;
        }
        let art = art.or_else(|| queue.get(index).and_then(|t| t.artwork_url.clone()));
        let entry = RecentContext { key: key.clone(), title, subtitle, art, queue, index, position, played_at: now_ms() };
        {
            let mut recent = self.home.recent.lock().unwrap();
            recent.retain(|c| c.key != key);
            recent.insert(0, entry);
            recent.truncate(MAX_RECENT);
        }
        *self.home.context.lock().unwrap() = Some(key);
        self.save_recent(index);
    }

    fn save_recent(&self, index: usize) {
        *self.home.last_write.lock().unwrap() = Some((index, Instant::now()));
        let recent = self.home.recent.lock().unwrap().clone();
        self.store.write("recent.json", &recent);
    }

    /// Wiedergabe-Stand in den laufenden Kontext übernehmen (bei jedem Sichern der Warteschlange).
    /// Gespeichert wird bei jedem Songwechsel, sonst höchstens alle 30 Sekunden.
    pub fn home_progress(self: &Arc<Self>) {
        let Some(key) = self.home.context.lock().unwrap().clone() else { return };
        let (current, position) = {
            let s = self.state.lock().unwrap();
            (s.current().cloned(), s.position.floor())
        };
        let Some(current) = current else { return };
        let index = {
            let mut recent = self.home.recent.lock().unwrap();
            let Some(c) = recent.iter_mut().find(|c| c.key == key) else { return };
            let k = key_of(&current);
            let index = match c.queue.iter().position(|t| key_of(t) == k) {
                Some(i) => i,
                // Weiter als die gemerkte Liste (z. B. Autoplay): Song anhängen
                None => {
                    c.queue.push(current);
                    if c.queue.len() > 200 {
                        c.queue.remove(0);
                    }
                    c.queue.len() - 1
                }
            };
            c.index = index;
            c.position = position;
            c.played_at = now_ms();
            index
        };
        let due = match *self.home.last_write.lock().unwrap() {
            Some((i, at)) => i != index || at.elapsed() >= Duration::from_secs(30),
            None => true,
        };
        if due {
            self.save_recent(index);
        }
    }

    /// Nach dem Start: gehört die wiederhergestellte Warteschlange zum zuletzt gehörten Kontext?
    pub fn restore_home_context(self: &Arc<Self>) {
        let current = self.state.lock().unwrap().current().map(key_of);
        let recent = self.home.recent.lock().unwrap();
        if let (Some(c), Some(k)) = (recent.first(), current) {
            if c.queue.get(c.index).is_some_and(|t| key_of(t) == k) {
                *self.home.context.lock().unwrap() = Some(c.key.clone());
            }
        }
    }

    /// Seite, zu der ein Kontext gehört (Radios und Stimmungen haben keine, gelöschte Playlists auch nicht)
    fn context_page(&self, key: &str) -> Option<PageKind> {
        let page = PageKind::from_key(key)?;
        match &page {
            PageKind::Playlist(id) if self.playlists.lock().unwrap().get(id).is_none() => None,
            _ => Some(page),
        }
    }

    /// Kachel unter „Weiterhören“: Kontext mit Song und Stelle fortsetzen
    pub fn continue_context(self: &Arc<Self>, i: usize) {
        let Some(c) = self.home.recent.lock().unwrap().get(i).cloned() else { return };
        if c.queue.is_empty() {
            return;
        }
        let context = self.home.context.lock().unwrap().clone();
        let (same, playing) = {
            let s = self.state.lock().unwrap();
            let same = context.as_deref() == Some(c.key.as_str())
                && s.current().map(key_of) == c.queue.get(c.index).map(key_of);
            (same, s.playing)
        };
        // Läuft schon (bzw. ist geladen): einfach weiter
        if same {
            if !playing {
                self.toggle_play();
            }
            return;
        }
        let index = c.index.min(c.queue.len() - 1);
        // Erst den Kontext setzen: Das Sichern der Warteschlange schreibt den Stand sonst in den alten
        *self.home.context.lock().unwrap() = Some(c.key.clone());
        {
            let mut s = self.state.lock().unwrap();
            s.original = c.queue.clone();
            s.queue = c.queue.clone();
            s.auto_from = None;
            s.index = Some(index);
            s.position = c.position;
        }
        self.sync_queue();
        self.load(index, c.position);
        {
            let mut recent = self.home.recent.lock().unwrap();
            if let Some(pos) = recent.iter().position(|x| x.key == c.key) {
                let mut entry = recent.remove(pos);
                entry.played_at = now_ms();
                recent.insert(0, entry);
            }
        }
        self.save_recent(index);
    }

    /// Stimmungs-Knopf: passende Musik mischen und gleich abspielen
    fn play_mood(self: &Arc<Self>, id: &str) {
        let Some(mood) = MOODS.iter().find(|m| m.0 == id) else { return };
        self.toast(&format!("„{}“ wird gemischt…", mood.1), false);
        let app = self.clone();
        self.rt.spawn(async move {
            match mood_mix(&app, mood).await {
                Ok(tracks) if !tracks.is_empty() => {
                    let _ = slint::invoke_from_event_loop(move || {
                        app.play_list(tracks, 0);
                        app.remember_context(format!("mood:{}", mood.0), mood.1.into(), "Stimmung".into(), None);
                    });
                }
                Ok(_) => app.toast(&format!("Zu „{}“ wurde nichts gefunden", mood.1), true),
                Err(e) => app.toast(&format!("„{}“ konnte nicht gestartet werden: {e}", mood.1), true),
            }
        });
    }

    /// „Mix speichern“: Tagesmix als eigene Wavely-Playlist übernehmen
    fn save_mix(self: &Arc<Self>) {
        let Some(PageKind::HomeMix(i)) = self.current_page() else { return };
        let Some(mix) = self.home.mixes.lock().unwrap().mixes.get(i).cloned() else { return };
        let (_, m, d) = local_date();
        let name = format!("{} vom {d:02}.{m:02}.", mix.title);
        self.playlist_create(&name, mix.tracks);
        self.toast(&format!("Als Playlist „{name}“ gespeichert"), false);
    }
}

use slint::ComponentHandle;

#[cfg(test)]
mod tests {
    use super::*;

    fn t(id: &str) -> Track {
        Track { source: "youtube".into(), id: id.into(), title: id.into(), ..Default::default() }
    }

    #[test]
    fn mixes_alternate() {
        let out = interleave(vec![t("a"), t("b")], vec![t("1"), t("2"), t("3"), t("4"), t("5")], 2);
        let ids: Vec<&str> = out.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(ids, ["a", "1", "2", "b", "3", "4", "5"]);
    }

    #[test]
    fn artists_spread() {
        let a = |id: &str, artist: &str| Track { artist: Some(artist.into()), ..t(id) };
        let out = spread(vec![a("1", "X"), a("2", "X"), a("3", "X"), a("4", "Y"), a("5", "Z")]);
        let ids: Vec<&str> = out.iter().map(|t| t.id.as_str()).collect();
        assert_eq!(ids, ["1", "4", "2", "5", "3"]);
    }

    #[test]
    fn labels() {
        assert_eq!(nice_label("WAVELY-PLAYLIST"), "Wavely-Playlist");
        assert_eq!(nice_label("KÜNSTLER"), "Künstler");
    }
}
