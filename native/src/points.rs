//! Punkte (Ticket #123): Für jeden Song, den man zum ersten Mal hört, gibt es Punkte.
//!
//! Das Punktekonto ist eine Buchungsliste (`points.json`): jeder Eintrag hat einen Grund
//! (`new_song`, später z. B. `spend_theme`), einen Betrag (+/−), eine Zeit und einen Bezug.
//! Der Kontostand ist die Summe. Ausgeben ist damit einfach eine Buchung mit negativem Betrag
//! (`Ledger::spend`), neue Belohnungen sind neue Gründe (`Ledger::award`).
//!
//! Wann es Punkte gibt (`new_song`):
//! - Der Song war noch nie in der Hörstatistik (`stats/plays.jsonl`) und hat noch keine
//!   Buchung. Derselbe Song aus einer anderen Quelle zählt nicht doppelt (`dedupe::SongKey`).
//! - Er wurde mindestens 30 Sekunden am Stück wirklich gehört (Spulen zählt nicht, siehe
//!   `App::stats_progress`); bei Songs unter einer Minute die Hälfte. Songs unter 30 s
//!   bringen nichts (Intros, Jingles). 30 s sind die übliche Schwelle (Spotify zählt so) –
//!   lang genug, dass bloßes Durchskippen nichts bringt, kurz genug, dass jeder echte
//!   Hörversuch zählt; 50 % wären bei langen Songs (Mixe, 10 Minuten) zu streng.
//! - Höchstens `DAILY_NEW_SONGS` Songs am Tag (gegen Ausnutzen, z. B. Playlists im
//!   30-Sekunden-Takt durchschalten). Darüber hinaus gehörte Songs gelten trotzdem als bekannt.
//!
//! Bonuspunkte aus Wochen-Challenges (Grund `challenge_<vorlage>`): siehe challenges.rs.
//!
//! Start: Keine Punkte rückwirkend. Alles, was schon in der Hörstatistik steht, gilt als
//! bekannt. Rückwirkend wäre unfair (manche haben Jahre an Verlauf, das Tageslimit ließe sich
//! nicht anwenden) und die Rangliste startet so für alle bei null.
//!
//! Cloud (mit Wavely-Konto, Regeln in firebase/firestore.rules):
//!  users/{uid}/points/{id} – die eigenen Buchungen (nur ich), damit alle Geräte denselben
//!                            Stand haben. Die ID eines neuen Songs hängt am Song selbst, darum
//!                            zählt derselbe Song auf zwei Geräten nur einmal.
//!  scores/{uid}            – Punkte dieser Woche/dieses Monats/insgesamt; schreiben nur ich,
//!                            lesen ich und meine Freunde (Rangliste)

use std::{
    collections::{HashMap, HashSet},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex,
    },
};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::{
    account::{doc_name, fnv_hash, to_fields},
    dedupe::SongKey,
    pages::{CardData, PageData, RowData, Target},
    player::Track,
    store::now_ms,
    App,
};

/// Grund: Song zum ersten Mal gehört
pub const NEW_SONG: &str = "new_song";
/// Punkte je neuem Song (Luft nach unten für kleinere Belohnungen später)
pub const NEW_SONG_POINTS: i64 = 10;
/// So lange muss ein neuer Song gehört werden (Sekunden)
pub const MIN_SECONDS: f64 = 30.0;
/// Kürzere Songs bringen keine Punkte (Sekunden)
pub const MIN_LENGTH: f64 = 30.0;
/// Höchstens so viele neue Songs am Tag bringen Punkte
pub const DAILY_NEW_SONGS: usize = 100;
/// Höchstwert je Woche (für die Firestore-Regeln: Plausibilität): neue Songs plus Bonus aus
/// den Wochen-Challenges (7000 + 500, siehe firestore.rules)
pub const MAX_WEEK: i64 = DAILY_NEW_SONGS as i64 * NEW_SONG_POINTS * 7 + crate::challenges::MAX_BONUS_WEEK;
/// Höchstwert je Monat: 31 Tage neue Songs plus Bonus aus bis zu 6 angebrochenen Wochen (31000 + 3000)
pub const MAX_MONTH: i64 = 31 * DAILY_NEW_SONGS as i64 * NEW_SONG_POINTS + 6 * crate::challenges::MAX_BONUS_WEEK;
/// Hinweis am Eintrag „Startseite“ so lange zeigen
const FLASH_MS: u64 = 4_000;
/// Punkte der Freunde höchstens so oft neu holen
const FRIENDS_FETCH_MS: u64 = 120_000;

pub(crate) const DAY: i64 = 86_400_000;

// --- Buchungsliste ------------------------------------------------------------------

/// Eine Buchung
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    /// Eindeutig; bei `new_song` aus dem Song selbst (gleiche ID auf allen Geräten)
    pub id: String,
    pub reason: String,
    /// Positiv: bekommen, negativ: ausgegeben
    pub amount: i64,
    /// Unix-Millisekunden
    pub at: u64,
    /// Bezug, z. B. „youtube:dQw4w9WgXcQ“ (lokale Dateien nur als Hash)
    #[serde(rename = "ref", default)]
    pub reference: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub title: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub artist: String,
    /// Gerät, auf dem gebucht wurde
    #[serde(default)]
    pub dev: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Ledger {
    /// Seit wann es Punkte gibt (Unix-ms): Davor Gehörtes zählt als bekannt
    pub started_at: u64,
    pub entries: Vec<Entry>,
    /// Diese Buchungen sind schon in der Cloud (IDs)
    pub synced: Vec<String>,
}

impl Ledger {
    /// Kontostand (Summe aller Buchungen)
    pub fn balance(&self) -> i64 {
        self.entries.iter().map(|e| e.amount).sum()
    }

    /// Bekommene Punkte im Zeitraum (`until` exklusiv)
    pub fn earned(&self, since: u64, until: u64) -> i64 {
        self.entries.iter().filter(|e| e.amount > 0 && e.at >= since && e.at < until).map(|e| e.amount).sum()
    }

    /// Ausgegebene Punkte insgesamt (positiv)
    pub fn spent(&self) -> i64 {
        -self.entries.iter().filter(|e| e.amount < 0).map(|e| e.amount).sum::<i64>()
    }

    /// Anzahl der Buchungen mit diesem Grund im Zeitraum
    pub fn count(&self, reason: &str, since: u64, until: u64) -> usize {
        self.entries.iter().filter(|e| e.reason == reason && e.at >= since && e.at < until).count()
    }

    pub fn has(&self, id: &str) -> bool {
        self.entries.iter().any(|e| e.id == id)
    }

    /// Punkte gutschreiben. `None`, wenn es die Buchung schon gibt oder der Betrag nicht positiv ist.
    pub fn award(&mut self, id: String, reason: &str, amount: i64, at: u64, reference: String) -> Option<&Entry> {
        if amount <= 0 || self.has(&id) {
            return None;
        }
        self.entries.push(Entry { id, reason: reason.into(), amount, at, reference, title: String::new(), artist: String::new(), dev: String::new() });
        self.entries.last()
    }

    /// Punkte ausgeben (Grund z. B. „spend_theme“). Schlägt fehl, wenn der Kontostand nicht reicht.
    #[allow(dead_code)]
    pub fn spend(&mut self, reason: &str, amount: i64, at: u64, reference: String) -> Result<&Entry, String> {
        if amount <= 0 {
            return Err("Ungültiger Betrag".into());
        }
        if self.balance() < amount {
            return Err("Nicht genug Punkte".into());
        }
        let id = format!("{reason}_{at}_{}", fnv_hash(&reference));
        if self.has(&id) {
            return Err("Schon gebucht".into());
        }
        self.entries.push(Entry { id, reason: reason.into(), amount: -amount, at, reference, title: String::new(), artist: String::new(), dev: String::new() });
        Ok(self.entries.last().expect("gerade angelegt"))
    }

    /// Buchungen anderer Geräte übernehmen (gleiche ID: die frühere gewinnt). `true`, wenn sich etwas geändert hat.
    pub fn merge(&mut self, remote: Vec<Entry>) -> bool {
        let mut changed = false;
        for r in remote {
            if r.id.is_empty() {
                continue;
            }
            match self.entries.iter_mut().find(|e| e.id == r.id) {
                Some(e) => {
                    if r.at < e.at {
                        *e = r.clone();
                        changed = true;
                    }
                    if !self.synced.contains(&r.id) {
                        self.synced.push(r.id.clone());
                    }
                }
                None => {
                    self.synced.push(r.id.clone());
                    self.entries.push(r);
                    changed = true;
                }
            }
        }
        if changed {
            self.entries.sort_by_key(|e| e.at);
        }
        changed
    }

    /// Noch nicht hochgeladene Buchungen
    pub fn unsynced(&self) -> Vec<Entry> {
        let synced: HashSet<&String> = self.synced.iter().collect();
        self.entries.iter().filter(|e| !synced.contains(&e.id)).cloned().collect()
    }

    pub fn mark_synced(&mut self, ids: &[String]) {
        for id in ids {
            if !self.synced.contains(id) {
                self.synced.push(id.clone());
            }
        }
    }

    /// Punkte dieser Woche, dieses Monats und insgesamt
    pub fn summary(&self, now: u64, offset: i64) -> Summary {
        let (week_since, week_key) = week_start(now, offset);
        let (month_since, month_key) = month_start(now, offset);
        let end = u64::MAX;
        Summary {
            week: self.earned(week_since, end),
            month: self.earned(month_since, end),
            total: self.earned(0, end),
            balance: self.balance(),
            songs_week: self.count(NEW_SONG, week_since, end),
            songs_total: self.count(NEW_SONG, 0, end),
            week_key,
            month_key,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Summary {
    pub week: i64,
    pub month: i64,
    /// Insgesamt bekommen
    pub total: i64,
    /// Kontostand (bekommen minus ausgegeben)
    pub balance: i64,
    pub songs_week: usize,
    pub songs_total: usize,
    /// Montag dieser Woche (Tage seit 1970, Ortszeit)
    pub week_key: i64,
    /// Jahr * 100 + Monat
    pub month_key: i64,
}

fn local_day(t: u64, offset: i64) -> i64 {
    (t as i64 + offset).div_euclid(DAY)
}

fn day_start(day: i64, offset: i64) -> u64 {
    (day * DAY - offset).max(0) as u64
}

/// Beginn der Woche (Montag 0 Uhr Ortszeit) und ihr Schlüssel (Tag des Montags)
pub fn week_start(now: u64, offset: i64) -> (u64, i64) {
    let today = local_day(now, offset);
    let monday = today - crate::story_stats::weekday(today) as i64;
    (day_start(monday, offset), monday)
}

/// Beginn des Monats (1. um 0 Uhr Ortszeit) und sein Schlüssel (Jahr * 100 + Monat)
pub fn month_start(now: u64, offset: i64) -> (u64, i64) {
    let today = local_day(now, offset);
    let (y, m, d) = crate::host::civil_from_days(today);
    (day_start(today - (d - 1), offset), y * 100 + m)
}

/// Beginn des heutigen Tages (Ortszeit)
pub fn today_start(now: u64, offset: i64) -> u64 {
    day_start(local_day(now, offset), offset)
}

// --- Neue Songs erkennen ------------------------------------------------------------

/// So lange muss `length` (Sekunden, 0 = unbekannt) gehört werden; `None`: bringt nie Punkte
pub fn threshold(length: f64) -> Option<f64> {
    if length <= 0.0 {
        return Some(MIN_SECONDS);
    }
    if length < MIN_LENGTH {
        return None;
    }
    Some((length / 2.0).min(MIN_SECONDS))
}

/// Gleiche ID für denselben Song – egal aus welcher Quelle, auf jedem Gerät
pub fn song_id(track: &Track) -> Option<String> {
    let key = SongKey::of(track);
    if key.title.is_empty() {
        return None;
    }
    Some(format!("ns_{}", fnv_hash(&format!("{}|{}", key.title, key.main_artist().unwrap_or("")))))
}

/// Bezug einer Buchung (lokale Pfade nur als Hash, die Buchung kommt in die Cloud)
fn song_ref(track: &Track) -> String {
    if track.source == "local" {
        format!("local:{}", fnv_hash(&track.id))
    } else {
        format!("{}:{}", track.source, track.id)
    }
}

/// Schon einmal gehörte Songs (aus der Hörstatistik), schnell durchsuchbar
#[derive(Default)]
pub struct Known {
    entries: HashSet<String>,
    by_title: HashMap<String, Vec<SongKey>>,
    /// Wiedergaben je Hauptkünstler vor Beginn der Woche `artists_week` (Wochen-Challenges)
    artists: HashMap<String, usize>,
    artists_week: i64,
}

impl Known {
    pub fn from_tracks<'a>(tracks: impl IntoIterator<Item = &'a Track>) -> Self {
        let mut known = Self::default();
        for t in tracks {
            known.add(t);
        }
        known
    }

    pub fn add(&mut self, track: &Track) {
        self.entries.insert(format!("{}:{}", track.source, track.id));
        let key = SongKey::of(track);
        if !key.title.is_empty() {
            self.by_title.entry(key.title.clone()).or_default().push(key);
        }
    }

    /// Hörstatistik (mit Zeiten) einlesen; Künstler werden nur bis zum Beginn der Woche gezählt
    pub fn from_plays(plays: &[crate::story_stats::Play], now: u64, offset: i64) -> Self {
        let (since, week) = week_start(now, offset);
        let mut known = Self { artists_week: week, ..Default::default() };
        for p in plays {
            let track = p.track();
            known.add(&track);
            if p.t < since {
                if let Some(a) = SongKey::of(&track).main_artist().filter(|a| !a.is_empty()) {
                    *known.artists.entry(a.to_string()).or_default() += 1;
                }
            }
        }
        known
    }

    /// Künstler vor dieser Woche kaum gehört (höchstens `challenges::RARE_MAX_PLAYS`-mal)?
    pub fn rare_artist(&self, track: &Track) -> bool {
        let key = SongKey::of(track);
        key.main_artist().filter(|a| !a.is_empty()).is_some_and(|a| self.artists.get(a).copied().unwrap_or(0) <= crate::challenges::RARE_MAX_PLAYS)
    }

    pub fn contains(&self, track: &Track) -> bool {
        if self.entries.contains(&format!("{}:{}", track.source, track.id)) {
            return true;
        }
        let key = SongKey::of(track);
        self.by_title.get(&key.title).is_some_and(|list| list.iter().any(|k| k.matches(&key)))
    }
}

/// Ergebnis der Prüfung eines gehörten Songs
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Check {
    /// Neu: so viele Punkte
    Award(i64),
    /// Schon bekannt
    Known,
    /// Neu, aber das Tageslimit ist erreicht
    Limit,
    /// Kein Titel: nicht zuzuordnen
    Unknown,
}

/// Song prüfen und ggf. buchen; merkt ihn sich in jedem Fall als bekannt
pub fn check_song(ledger: &mut Ledger, known: &mut Known, track: &Track, now: u64, offset: i64, device: &str) -> Check {
    let Some(id) = song_id(track) else { return Check::Unknown };
    let new = !ledger.has(&id) && !known.contains(track);
    known.add(track);
    if !new {
        return Check::Known;
    }
    if ledger.count(NEW_SONG, today_start(now, offset), u64::MAX) >= DAILY_NEW_SONGS {
        return Check::Limit;
    }
    let artist = crate::wavely::first_artist(track);
    match ledger.award(id, NEW_SONG, NEW_SONG_POINTS, now, song_ref(track)) {
        Some(_) => {
            if let Some(e) = ledger.entries.last_mut() {
                e.title = track.title.chars().take(120).collect();
                e.artist = artist.chars().take(120).collect();
                e.dev = device.to_string();
            }
            Check::Award(NEW_SONG_POINTS)
        }
        None => Check::Known,
    }
}

// --- Zustand in der App -------------------------------------------------------------

/// Punktestand eines Freundes (aus scores/{uid})
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Score {
    pub name: String,
    pub week: i64,
    pub week_key: i64,
    pub total: i64,
}

impl Score {
    pub fn parse(v: &Value) -> Self {
        Self {
            name: v["name"].as_str().unwrap_or("").to_string(),
            week: v["week"].as_i64().unwrap_or(0),
            week_key: v["weekKey"].as_i64().unwrap_or(0),
            total: v["total"].as_i64().unwrap_or(0),
        }
    }

    /// Punkte in der Woche `week_key` (ein alter Stand aus einer früheren Woche zählt als 0)
    pub fn week_points(&self, week_key: i64) -> i64 {
        if self.week_key == week_key {
            self.week
        } else {
            0
        }
    }
}

#[derive(Default)]
pub struct Points {
    pub ledger: Mutex<Ledger>,
    /// Bekannte Songs (None: beim nächsten Bedarf aus der Hörstatistik bauen)
    known: Mutex<Option<Known>>,
    /// Zuletzt nach scores/ geschriebener Stand (None: noch nichts)
    shared: Mutex<Option<(Summary, String)>>,
    /// Buchungen anderer Geräte bis hierhin geholt (ms)
    downloaded_at: AtomicU64,
    /// Punkte der Freunde (uid → Stand)
    pub friends: Mutex<HashMap<String, Score>>,
    friends_fetched: AtomicU64,
    flash_token: AtomicU64,
    /// Wochen-Challenges (challenges.json). Sperren immer nach `ledger`.
    pub challenges: Mutex<crate::challenges::Week>,
    /// Nur Testmodus: nichts in die Cloud
    demo: AtomicBool,
}

impl Points {
    pub fn load(store: &crate::store::Store) -> Self {
        let mut ledger: Ledger = store.read("points.json");
        if ledger.started_at == 0 {
            // Erster Start mit Punkten: alles bisher Gehörte gilt als bekannt (keine Punkte rückwirkend)
            ledger.started_at = now_ms();
            store.write("points.json", &ledger);
        }
        let challenges = store.read("challenges.json");
        Self { ledger: Mutex::new(ledger), challenges: Mutex::new(challenges), ..Default::default() }
    }

    /// Nach neuen Einträgen anderer Geräte in der Hörstatistik: bekannte Songs neu aufbauen
    pub fn invalidate_known(&self) {
        *self.known.lock().unwrap() = None;
    }

    pub fn reset_cloud(&self) {
        *self.shared.lock().unwrap() = None;
        self.downloaded_at.store(0, Ordering::SeqCst);
        self.friends.lock().unwrap().clear();
        self.friends_fetched.store(0, Ordering::SeqCst);
    }

    pub fn summary(&self) -> Summary {
        self.ledger.lock().unwrap().summary(now_ms(), crate::host::local_offset_ms())
    }

    /// Neu entdeckte Songs und Punkte dafür im Zeitraum (für die Story)
    pub fn discovered(&self, since: u64, until: u64) -> (usize, i64) {
        let l = self.ledger.lock().unwrap();
        let songs = l.count(NEW_SONG, since, until);
        let points = l.entries.iter().filter(|e| e.reason == NEW_SONG && e.at >= since && e.at < until).map(|e| e.amount).sum();
        (songs, points)
    }

    pub fn started_at(&self) -> u64 {
        self.ledger.lock().unwrap().started_at
    }
}

/// Zahl mit Tausenderpunkt
fn fmt(n: i64) -> String {
    if n < 0 {
        return format!("−{}", crate::recap::fmt(n.unsigned_abs()));
    }
    crate::recap::fmt(n as u64)
}

fn stat(value: i64, label: &str) -> CardData {
    CardData { title: fmt(value), subtitle: label.into(), art: None, round: false, target: Target::Action(String::new()) }
}

/// Abschnitt „Deine Punkte“ (Startseite)
pub fn home_section(app: &Arc<App>, p: &mut PageData) {
    if !app.settings.lock().unwrap().module_on("points") {
        return;
    }
    let s = app.points.summary();
    p.heading("Deine Punkte");
    let mut cards = vec![stat(s.week, "Punkte diese Woche"), stat(s.month, "diesen Monat"), stat(s.total, "insgesamt")];
    if s.balance != s.total {
        cards.push(stat(s.balance, "Kontostand"));
    }
    p.rows.push(RowData { kind: "stats", cards, ..Default::default() });
    let hint = if s.songs_total == 0 {
        format!("Für jeden Song, den du zum ersten Mal hörst, bekommst du {NEW_SONG_POINTS} Punkte.")
    } else {
        format!(
            "{} neu entdeckt diese Woche · {NEW_SONG_POINTS} Punkte für jeden Song, den du zum ersten Mal hörst",
            plural(s.songs_week as i64, "Song", "Songs")
        )
    };
    let friends = app.account.logged_in().is_some() && app.settings.lock().unwrap().module_on("friends");
    if friends {
        p.rows.push(RowData {
            kind: "setting",
            label: "button".into(),
            text: "Rangliste mit Freunden".into(),
            subtext: hint,
            cards: vec![CardData { title: "Ansehen".into(), subtitle: String::new(), art: None, round: false, target: Target::Action("points:ranking".into()) }],
            ..Default::default()
        });
    } else {
        p.text(hint);
    }
    challenges_section(app, p);
}

/// Wochen-Challenges unter „Deine Punkte“: je Challenge eine Zeile mit Fortschrittsbalken
fn challenges_section(app: &Arc<App>, p: &mut PageData) {
    let (now, offset) = (now_ms(), crate::host::local_offset_ms());
    let status = {
        let ledger = app.points.ledger.lock().unwrap();
        let mut week = app.points.challenges.lock().unwrap();
        if week.ensure(now, offset, app.challenge_friends()) {
            app.store.write("challenges.json", &*week);
        }
        week.status(&ledger, now, offset)
    };
    if status.is_empty() {
        return;
    }
    let (week_since, _) = week_start(now, offset);
    let days_left = ((week_since + 7 * DAY as u64).saturating_sub(now) as i64 + DAY - 1) / DAY;
    let open = status.iter().filter(|s| !s.done).count();
    p.text(if open == 0 {
        "Wochen-Challenges: alle geschafft! Nächsten Montag gibt es neue.".to_string()
    } else if days_left <= 1 {
        "Wochen-Challenges · Bonuspunkte noch bis heute Abend".to_string()
    } else {
        format!("Wochen-Challenges · Bonuspunkte noch {days_left} Tage")
    });
    for s in status {
        let t = s.template;
        let subtext = if s.done {
            format!("Geschafft · +{} Punkte", t.bonus)
        } else if t.target == 1 {
            format!("Noch offen · +{} Punkte", t.bonus)
        } else {
            format!("{} von {} · +{} Punkte", s.count, t.target, t.bonus)
        };
        p.rows.push(RowData {
            kind: "setting",
            label: "progress".into(),
            text: t.title.into(),
            subtext,
            number: s.done as i32,
            values: vec![s.count as f32 / t.target.max(1) as f32],
            ..Default::default()
        });
    }
}

fn plural(n: i64, one: &str, many: &str) -> String {
    format!("{} {}", fmt(n), if n == 1 { one } else { many })
}

/// Rangliste dieser Woche (Freunde-Seite): Ich und meine Freunde, meiste Punkte zuerst
pub fn ranking(app: &Arc<App>, me: &str) -> Vec<(String, i64, bool)> {
    let summary = app.points.summary();
    let scores = app.points.friends.lock().unwrap().clone();
    let mut list: Vec<(String, i64, bool)> = app
        .friends
        .friends
        .lock()
        .unwrap()
        .iter()
        .filter(|f| f.uid != me)
        .map(|f| {
            let score = scores.get(&f.uid);
            let name = score.map(|s| s.name.clone()).filter(|n| !n.is_empty()).unwrap_or_else(|| f.name.clone());
            (name, score.map_or(0, |s| s.week_points(summary.week_key)), false)
        })
        .collect();
    list.push(("Du".into(), summary.week, true));
    list.sort_by(|a, b| b.1.cmp(&a.1).then(b.2.cmp(&a.2)).then_with(|| a.0.to_lowercase().cmp(&b.0.to_lowercase())));
    list
}

/// Abschnitt „Rangliste · diese Woche“ (Freunde-Seite)
pub fn ranking_section(app: &Arc<App>, p: &mut PageData, me: &str) {
    if !app.settings.lock().unwrap().module_on("points") || app.friends.friends.lock().unwrap().is_empty() {
        return;
    }
    p.heading("Rangliste · diese Woche");
    let list = ranking(app, me);
    let mut place = 0;
    let mut last = None;
    for (i, (name, points, me)) in list.iter().enumerate() {
        // Gleich viele Punkte: gleicher Platz
        if last != Some(*points) {
            place = i + 1;
            last = Some(*points);
        }
        p.rows.push(RowData {
            kind: "setting",
            label: "none".into(),
            text: format!("{place}. {name}"),
            subtext: if *me { format!("{} · das bist du", plural(*points, "Punkt", "Punkte")) } else { plural(*points, "Punkt", "Punkte") },
            ..Default::default()
        });
    }
}

impl App {
    pub(crate) fn points_on(&self) -> bool {
        self.settings.lock().unwrap().module_on("points")
    }

    /// Aus `stats_progress`: Der laufende Song ist lange genug gehört – neu? Dann Punkte.
    pub fn points_heard(self: &Arc<Self>, track: Track) {
        if !self.points_on() {
            return;
        }
        let app = self.clone();
        // Hörstatistik lesen kann bei langem Verlauf etwas dauern: nicht im UI-Thread
        self.rt.spawn_blocking(move || {
            let device = app.account.logged_in().map(|s| s.device).unwrap_or_default();
            let (now, offset) = (now_ms(), crate::host::local_offset_ms());
            let (result, rare) = {
                let mut known = app.points.known.lock().unwrap();
                // Neu bauen, wenn noch nicht da oder eine neue Woche angefangen hat (Künstler-Zählung)
                if known.as_ref().is_none_or(|k| k.artists_week != week_start(now, offset).1) {
                    let plays: Vec<crate::story_stats::Play> = app.store.load_plays(0).iter().map(crate::story_stats::Play::from_value).collect();
                    *known = Some(Known::from_plays(&plays, now, offset));
                }
                let known = known.as_mut().expect("eben gebaut");
                let rare = known.rare_artist(&track);
                let mut ledger = app.points.ledger.lock().unwrap();
                let result = check_song(&mut ledger, known, &track, now, offset, &device);
                if matches!(result, Check::Award(_)) {
                    app.store.write("points.json", &*ledger);
                }
                (result, rare)
            };
            // Wochen-Challenges: nur echte Ereignisse (gleiche Schwelle wie für Punkte)
            use crate::challenges::Kind;
            let mut events = vec![(Kind::Days, local_day(now, offset).to_string())];
            if let Some(id) = song_id(&track) {
                if rare {
                    events.push((Kind::RareArtists, id.clone()));
                }
                if app.together_with_others() {
                    events.push((Kind::Together, id));
                }
            }
            let completed = app.challenge_events(&events);
            if let Check::Award(points) = result {
                if !completed {
                    app.points_flash(points);
                }
                let a = app.clone();
                let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Home)));
            }
        });
    }

    /// Kurzer Hinweis am Eintrag „Startseite“ („+10“), verschwindet von selbst
    fn points_flash(self: &Arc<Self>, points: i64) {
        let token = self.points.flash_token.fetch_add(1, Ordering::SeqCst) + 1;
        let text = format!("+{points}");
        self.ui(move |ui| {
            use slint::ComponentHandle;
            ui.global::<crate::Nav>().set_points_flash(text.into());
        });
        let app = self.clone();
        self.rt.spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(FLASH_MS)).await;
            if app.points.flash_token.load(Ordering::SeqCst) == token {
                app.ui(|ui| {
                    use slint::ComponentHandle;
                    ui.global::<crate::Nav>().set_points_flash("".into());
                });
            }
        });
    }

    /// Ereignisse für die Wochen-Challenges zählen und geschaffte gutschreiben.
    /// `true`, wenn dabei eine Challenge geschafft wurde (Hinweis ist dann schon gezeigt).
    pub fn challenge_events(self: &Arc<Self>, events: &[(crate::challenges::Kind, String)]) -> bool {
        if !self.points_on() {
            return false;
        }
        let (now, offset) = (now_ms(), crate::host::local_offset_ms());
        let friends = self.challenge_friends();
        let changed = {
            let mut week = self.points.challenges.lock().unwrap();
            let mut changed = week.ensure(now, offset, friends);
            for (kind, key) in events {
                changed |= week.record(*kind, key);
            }
            if changed {
                self.store.write("challenges.json", &*week);
            }
            changed
        };
        if changed {
            let a = self.clone();
            let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Home)));
        }
        self.challenges_check()
    }

    /// Stand der laufenden Woche (für den Abgleich, devices.rs)
    pub(crate) fn challenge_week(&self) -> crate::challenges::Week {
        let friends = self.challenge_friends();
        let mut week = self.points.challenges.lock().unwrap();
        if week.ensure(now_ms(), crate::host::local_offset_ms(), friends) {
            self.store.write("challenges.json", &*week);
        }
        week.clone()
    }

    /// Mit anderen Geräten vereinigten Stand übernehmen (nur wenn noch dieselbe Woche läuft)
    pub(crate) fn challenge_take(self: &Arc<Self>, merged: crate::challenges::Week) {
        {
            let mut week = self.points.challenges.lock().unwrap();
            if week.week_key != merged.week_key {
                return;
            }
            let mut new = merged;
            // Seit dem Lesen hier Gezähltes behalten
            for (kind, keys) in &week.progress {
                let list = new.progress.entry(kind.clone()).or_default();
                for key in keys {
                    if !list.contains(key) {
                        list.push(key.clone());
                    }
                }
            }
            if *week == new {
                return;
            }
            *week = new;
            self.store.write("challenges.json", &*week);
        }
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Home)));
        self.challenges_check();
    }

    /// Freundes-Challenges möglich (Konto und Freunde an)?
    fn challenge_friends(&self) -> bool {
        self.account.logged_in().is_some() && self.settings.lock().unwrap().module_on("friends")
    }

    /// Geschaffte Challenges gutschreiben (auch nach dem Abgleich: neue Songs anderer Geräte zählen mit)
    pub fn challenges_check(self: &Arc<Self>) -> bool {
        if !self.points_on() {
            return false;
        }
        let device = self.account.logged_in().map(|s| s.device).unwrap_or_default();
        let (now, offset) = (now_ms(), crate::host::local_offset_ms());
        let done = {
            let mut ledger = self.points.ledger.lock().unwrap();
            let mut week = self.points.challenges.lock().unwrap();
            if week.ensure(now, offset, self.challenge_friends()) {
                self.store.write("challenges.json", &*week);
            }
            let done = week.complete(&mut ledger, now, offset, &device);
            if !done.is_empty() {
                self.store.write("points.json", &*ledger);
            }
            done
        };
        let Some(first) = done.first() else { return false };
        let bonus: i64 = done.iter().map(|t| t.bonus).sum();
        self.points_flash(bonus);
        let text = if done.len() == 1 {
            format!("Challenge geschafft: {} · +{} Punkte", first.title, first.bonus)
        } else {
            format!("{} Challenges geschafft · +{bonus} Punkte", done.len())
        };
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            a.toast(&text, false);
            a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Home));
        });
        true
    }

    /// Knöpfe mit „points:…“
    pub fn points_action(self: &Arc<Self>, action: &str) -> bool {
        match action {
            "points:ranking" => {
                self.show_view("friends");
                true
            }
            _ => false,
        }
    }

    /// Aus dem Abgleich (jede Minute): Buchungen hoch- und herunterladen, Stand für Freunde
    pub async fn points_sync(self: &Arc<Self>) -> Result<(), String> {
        if self.points.demo.load(Ordering::SeqCst) || std::env::var_os("WAVELY_TEST_STEPS").is_some() {
            return Ok(());
        }
        let Some(session) = self.account.logged_in() else { return Ok(()) };
        let uid = session.uid.clone();
        if !self.points_on() {
            // Abgeschaltet: Freunde sehen keinen (alten) Stand mehr
            if self.points.shared.lock().unwrap().take().is_some() {
                let _ = self.account.delete_doc(&format!("scores/{uid}")).await;
            }
            return Ok(());
        }
        // 1. Eigene Buchungen hochladen
        let pending = self.points.ledger.lock().unwrap().unsynced();
        if !pending.is_empty() {
            let writes: Vec<Value> = pending
                .iter()
                .map(|e| {
                    let mut data = serde_json::to_value(e).unwrap_or_default();
                    if let Some(o) = data.as_object_mut() {
                        if e.dev.is_empty() {
                            o.insert("dev".into(), json!(session.device));
                        }
                    }
                    json!({
                        "update": { "name": doc_name(&format!("users/{uid}/points/{}", e.id)), "fields": to_fields(&data) },
                        "updateTransforms": [{ "fieldPath": "syncedAt", "setToServerValue": "REQUEST_TIME" }]
                    })
                })
                .collect();
            self.account.commit(writes).await?;
            let ids: Vec<String> = pending.iter().map(|e| e.id.clone()).collect();
            let mut ledger = self.points.ledger.lock().unwrap();
            ledger.mark_synced(&ids);
            self.store.write("points.json", &*ledger);
        }
        // 2. Buchungen anderer Geräte holen
        let started = now_ms();
        let since = self.points.downloaded_at.load(Ordering::SeqCst);
        let remote = self.account.fetch_recent(&uid, "points", "syncedAt", since, &session.device).await?;
        self.points.downloaded_at.store(started.saturating_sub(60_000), Ordering::SeqCst);
        let remote: Vec<Entry> = remote.into_iter().filter_map(|v| serde_json::from_value(v).ok()).collect();
        if !remote.is_empty() {
            let changed = {
                let mut ledger = self.points.ledger.lock().unwrap();
                let changed = ledger.merge(remote);
                if changed {
                    self.store.write("points.json", &*ledger);
                }
                changed
            };
            if changed {
                let a = self.clone();
                let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Home | crate::nav::PageKind::Friends)));
                // Neue Songs anderer Geräte zählen für „Entdecke … neue Songs“ mit
                self.challenges_check();
            }
        }
        // 3. Stand für Freunde (nur wenn sich etwas geändert hat)
        let summary = self.points.summary();
        let fresh = self.points.shared.lock().unwrap().as_ref().is_none_or(|(s, name)| *s != summary || *name != session.name);
        if fresh {
            let data = json!({
                "name": session.name.chars().take(60).collect::<String>(),
                "week": summary.week.clamp(0, MAX_WEEK),
                "weekKey": summary.week_key,
                "month": summary.month.clamp(0, MAX_MONTH),
                "monthKey": summary.month_key,
                "total": summary.total.max(0),
                "at": now_ms(),
            });
            self.account.set_doc(&format!("scores/{uid}"), &data, false).await?;
            *self.points.shared.lock().unwrap() = Some((summary, session.name.clone()));
        }
        Ok(())
    }

    /// Punkte der Freunde holen (Freunde-Seite, höchstens alle 2 Minuten)
    pub async fn points_fetch_friends(self: &Arc<Self>) {
        if self.points.demo.load(Ordering::SeqCst) || !self.points_on() {
            return;
        }
        let now = now_ms();
        if now.saturating_sub(self.points.friends_fetched.load(Ordering::SeqCst)) < FRIENDS_FETCH_MS {
            return;
        }
        let friends = self.friends.friends.lock().unwrap().clone();
        if friends.is_empty() {
            return;
        }
        self.points.friends_fetched.store(now, Ordering::SeqCst);
        let paths: Vec<String> = friends.iter().map(|f| format!("scores/{}", f.uid)).collect();
        let found = match self.account.batch_get(&paths).await {
            Ok(found) => found,
            Err(_) => {
                let mut found = Vec::new();
                for path in &paths {
                    if let Ok(doc) = self.account.get_doc(path).await {
                        found.push((path.clone(), doc));
                    }
                }
                found
            }
        };
        let map: HashMap<String, Score> = found
            .into_iter()
            .filter_map(|(path, doc)| Some((path.strip_prefix("scores/")?.to_string(), Score::parse(&doc?))))
            .collect();
        let changed = *self.points.friends.lock().unwrap() != map;
        *self.points.friends.lock().unwrap() = map;
        if changed {
            let a = self.clone();
            let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, crate::nav::PageKind::Friends)));
        }
    }
}

/// Nur für automatische Tests (WAVELY_TEST_STEPS „points-demo“): Beispiel-Buchungen und
/// Punkte von Freunden zeigen, ohne Konto und ohne Firebase. Danach z. B. „view=home“,
/// „friends-demo“ oder „story=month“.
pub fn demo(app: &Arc<App>) {
    app.points.demo.store(true, Ordering::SeqCst);
    let now = now_ms();
    let offset = crate::host::local_offset_ms();
    let (week_since, week_key) = week_start(now, offset);
    {
        let mut l = app.points.ledger.lock().unwrap();
        l.started_at = now.saturating_sub(60 * DAY as u64);
        l.entries.clear();
        // 34 neue Songs, verteilt über die letzten 50 Tage, davon einige diese Woche
        for i in 0..34u64 {
            let at = if i < 9 { week_since + i * 3_600_000 } else { now.saturating_sub((i - 8) * DAY as u64 * 2) };
            l.entries.push(Entry {
                id: format!("ns_demo{i}"),
                reason: NEW_SONG.into(),
                amount: NEW_SONG_POINTS,
                at: at.min(now),
                reference: format!("youtube:demo{i}"),
                title: format!("Song {i}"),
                artist: "Demo".into(),
                dev: "demo".into(),
            });
        }
        l.entries.sort_by_key(|e| e.at);
    }
    let mut friends = HashMap::new();
    friends.insert("lea".to_string(), Score { name: "Lea".into(), week: 140, week_key, total: 2210 });
    friends.insert("max".to_string(), Score { name: "Max".into(), week: 90, week_key, total: 640 });
    // Tom hat diese Woche noch nichts (alter Stand aus der Vorwoche)
    friends.insert("tom".to_string(), Score { name: "Tom".into(), week: 300, week_key: week_key - 7, total: 900 });
    *app.points.friends.lock().unwrap() = friends;
    app.points.friends_fetched.store(now + 3_600_000, Ordering::SeqCst);
    // Wochen-Challenges: „Neue Songs“ 9 von 20 (aus den Buchungen oben), „Zusammen hören“
    // 1 von 3, „Kaum gehörte Künstler“ wird gleich geschafft (Bonus, Hinweis „+50“)
    {
        use crate::challenges::{Kind, Week};
        let mut week = app.points.challenges.lock().unwrap();
        *week = Week { week_key, chosen: vec!["discover".into(), "rare_artists".into(), "together".into()], ..Default::default() };
        for i in 0..4 {
            week.record(Kind::RareArtists, &format!("ns_rare{i}"));
        }
        week.record(Kind::Together, "ns_demo1");
    }
    app.challenge_events(&[(crate::challenges::Kind::RareArtists, "ns_rare4".into())]);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(source: &str, id: &str, title: &str, artist: &str, duration: f64) -> Track {
        Track { source: source.into(), id: id.into(), title: title.into(), artist: Some(artist.into()), duration, ..Default::default() }
    }

    // Mittwoch, 9.12.2026 12:00 UTC
    const NOW: u64 = 1_796_817_600_000;

    #[test]
    fn balance_is_the_sum() {
        let mut l = Ledger::default();
        assert!(l.award("a".into(), NEW_SONG, 10, 1, "x".into()).is_some());
        assert!(l.award("a".into(), NEW_SONG, 10, 2, "x".into()).is_none(), "gleiche Buchung nicht doppelt");
        assert!(l.award("b".into(), NEW_SONG, 0, 2, "x".into()).is_none(), "kein Betrag");
        l.award("b".into(), NEW_SONG, 10, 3, "y".into());
        assert_eq!(l.balance(), 20);
        assert!(l.spend("spend_theme", 25, 4, "dark".into()).is_err(), "nicht genug Punkte");
        let e = l.spend("spend_theme", 15, 4, "dark".into()).unwrap().clone();
        assert_eq!(e.amount, -15);
        assert_eq!(l.balance(), 5);
        assert_eq!(l.earned(0, u64::MAX), 20, "Ausgeben zählt nicht als Verdienst");
        assert_eq!(l.spent(), 15);
    }

    #[test]
    fn periods() {
        // Mittwoch → Montag derselben Woche, Monat ab dem 1.
        let (week, key) = week_start(NOW, 0);
        assert_eq!(crate::host::civil_from_days(key), (2026, 12, 7));
        assert_eq!(week, crate::host::days_from_civil(2026, 12, 7) as u64 * DAY as u64);
        let (month, key) = month_start(NOW, 0);
        assert_eq!(key, 202612);
        assert_eq!(month, crate::host::days_from_civil(2026, 12, 1) as u64 * DAY as u64);
        // Ortszeit: Sonntag 23:30 UTC ist in Berlin (UTC+1) schon Montag
        let sunday_late = crate::host::days_from_civil(2026, 12, 13) as u64 * DAY as u64 + 23 * 3_600_000 + 1_800_000;
        assert_eq!(crate::host::civil_from_days(week_start(sunday_late, 3_600_000).1), (2026, 12, 14));
        assert_eq!(crate::host::civil_from_days(week_start(sunday_late, 0).1), (2026, 12, 7));
    }

    #[test]
    fn summary_counts_week_month_total() {
        let mut l = Ledger::default();
        let (week, _) = week_start(NOW, 0);
        let (month, _) = month_start(NOW, 0);
        l.award("old".into(), NEW_SONG, 10, month - 1, String::new());
        l.award("month".into(), NEW_SONG, 10, month + 1, String::new());
        l.award("week".into(), NEW_SONG, 10, week + 1, String::new());
        let s = l.summary(NOW, 0);
        assert_eq!((s.week, s.month, s.total, s.balance), (10, 20, 30, 30));
        assert_eq!((s.songs_week, s.songs_total), (1, 3));
    }

    #[test]
    fn threshold_rules() {
        assert_eq!(threshold(240.0), Some(30.0));
        assert_eq!(threshold(40.0), Some(20.0));
        assert_eq!(threshold(20.0), None, "zu kurz");
        assert_eq!(threshold(0.0), Some(30.0), "Länge unbekannt");
    }

    #[test]
    fn only_new_songs_bring_points() {
        let old = song("youtube", "a1", "Bohemian Rhapsody (Official Video)", "Queen", 355.0);
        let mut known = Known::from_tracks([&old]);
        let mut l = Ledger::default();
        // Schon gehört – auch aus einer anderen Quelle
        assert_eq!(check_song(&mut l, &mut known, &old, NOW, 0, "pc"), Check::Known);
        let spotify = song("spotify", "s1", "Bohemian Rhapsody", "Queen", 354.0);
        assert_eq!(check_song(&mut l, &mut known, &spotify, NOW, 0, "pc"), Check::Known);
        // Neu
        let new = song("youtube", "b2", "Under Pressure", "Queen", 248.0);
        assert_eq!(check_song(&mut l, &mut known, &new, NOW, 0, "pc"), Check::Award(NEW_SONG_POINTS));
        assert_eq!(l.entries[0].title, "Under Pressure");
        assert_eq!(l.entries[0].dev, "pc");
        // Gleicher Song nochmal oder aus SoundCloud: nichts mehr
        assert_eq!(check_song(&mut l, &mut known, &new, NOW + 1, 0, "pc"), Check::Known);
        let sc = song("soundcloud", "c3", "Under Pressure (Lyrics)", "Queen", 250.0);
        assert_eq!(check_song(&mut l, &mut known, &sc, NOW + 2, 0, "pc"), Check::Known);
        // Andere Fassung ist ein anderer Song
        let live = song("youtube", "d4", "Under Pressure (Live)", "Queen", 260.0);
        assert_eq!(check_song(&mut l, &mut known, &live, NOW + 3, 0, "pc"), Check::Award(NEW_SONG_POINTS));
        // Ohne Titel nicht zuzuordnen
        assert_eq!(check_song(&mut l, &mut known, &song("youtube", "e", "", "X", 200.0), NOW, 0, "pc"), Check::Unknown);
        assert_eq!(l.balance(), 2 * NEW_SONG_POINTS);
    }

    #[test]
    fn local_paths_stay_private() {
        let mut l = Ledger::default();
        let mut known = Known::default();
        let t = song("local", "C:\\Users\\sarah\\Musik\\song.mp3", "Mein Song", "Ich", 200.0);
        check_song(&mut l, &mut known, &t, NOW, 0, "pc");
        assert!(l.entries[0].reference.starts_with("local:"));
        assert!(!l.entries[0].reference.contains("sarah"));
    }

    #[test]
    fn daily_limit() {
        let mut l = Ledger::default();
        let mut known = Known::default();
        for i in 0..DAILY_NEW_SONGS {
            let t = song("youtube", &format!("id{i}"), &format!("Song {i}"), "A", 200.0);
            assert_eq!(check_song(&mut l, &mut known, &t, NOW + i as u64, 0, "pc"), Check::Award(NEW_SONG_POINTS));
        }
        let extra = song("youtube", "x", "Noch einer", "A", 200.0);
        assert_eq!(check_song(&mut l, &mut known, &extra, NOW + 1000, 0, "pc"), Check::Limit);
        // Gilt danach als bekannt; am nächsten Tag gibt es für neue Songs wieder Punkte
        assert_eq!(check_song(&mut l, &mut known, &extra, NOW + DAY as u64, 0, "pc"), Check::Known);
        let tomorrow = song("youtube", "y", "Morgen neu", "A", 200.0);
        assert_eq!(check_song(&mut l, &mut known, &tomorrow, NOW + DAY as u64, 0, "pc"), Check::Award(NEW_SONG_POINTS));
    }

    #[test]
    fn same_song_on_two_devices_counts_once() {
        let yt = song("youtube", "a", "Song", "Band", 200.0);
        let sp = song("spotify", "b", "Song", "Band", 201.0);
        assert_eq!(song_id(&yt), song_id(&sp));
        let mut pc = Ledger::default();
        let mut laptop = Ledger::default();
        check_song(&mut pc, &mut Known::default(), &yt, NOW, 0, "pc");
        check_song(&mut laptop, &mut Known::default(), &sp, NOW + 5, 0, "laptop");
        let remote = laptop.entries.clone();
        assert!(!pc.merge(remote), "frühere Buchung bleibt");
        assert_eq!(pc.balance(), NEW_SONG_POINTS);
        assert!(laptop.merge(pc.entries.clone()));
        assert_eq!(laptop.entries.len(), 1);
        assert_eq!(laptop.entries[0].dev, "pc");
        assert!(laptop.unsynced().is_empty());
    }

    #[test]
    fn sync_bookkeeping_and_file_format() {
        let mut l = Ledger { started_at: 5, ..Default::default() };
        l.award("a".into(), NEW_SONG, 10, 1, "youtube:x".into());
        l.award("b".into(), NEW_SONG, 10, 2, "youtube:y".into());
        assert_eq!(l.unsynced().len(), 2);
        l.mark_synced(&["a".into()]);
        assert_eq!(l.unsynced().iter().map(|e| e.id.as_str()).collect::<Vec<_>>(), ["b"]);
        let json = serde_json::to_value(&l).unwrap();
        assert_eq!(json["entries"][0]["ref"], "youtube:x");
        assert_eq!(json["entries"][0]["reason"], "new_song");
        assert!(json["entries"][0].get("synced").is_none());
        let back: Ledger = serde_json::from_value(json).unwrap();
        assert_eq!(back.started_at, 5);
        assert_eq!(back.unsynced().len(), 1);
    }

    #[test]
    fn rare_artists_count_only_plays_before_this_week() {
        let (week, _) = week_start(NOW, 0);
        let play = |t: u64, title: &str, artist: &str| crate::story_stats::Play::from_value(&json!({ "t": t, "s": 200, "src": "youtube", "id": title, "title": title, "artist": artist, "d": 200.0 }));
        let mut plays: Vec<_> = (0..3).map(|i| play(week - 1000 - i, &format!("Hit {i}"), "Oft")).collect();
        plays.extend((0..2).map(|i| play(week - 1000 - i, &format!("Song {i}"), "Selten")));
        // Diese Woche schon oft gehört: zählt nicht gegen „kaum gehört“
        plays.extend((0..5).map(|i| play(week + 1000 + i, &format!("Neu {i}"), "Neu entdeckt")));
        let known = Known::from_plays(&plays, NOW, 0);
        assert!(!known.rare_artist(&song("youtube", "x", "Noch ein Hit", "Oft", 200.0)));
        assert!(known.rare_artist(&song("youtube", "y", "Noch ein Song", "Selten", 200.0)));
        assert!(known.rare_artist(&song("youtube", "z", "Neu 9", "Neu entdeckt", 200.0)));
        assert!(known.rare_artist(&song("youtube", "w", "Ganz neu", "Unbekannt", 200.0)));
        assert!(!known.rare_artist(&song("youtube", "v", "Ohne Künstler", "", 200.0)));
        assert!(known.contains(&song("youtube", "Neu 1", "Neu 1", "Neu entdeckt", 200.0)), "alle Wiedergaben gelten als bekannt");
    }

    #[test]
    fn friend_scores_from_older_weeks_count_as_zero() {
        let s = Score::parse(&json!({ "name": "Lea", "week": 50, "weekKey": 100, "total": 300 }));
        assert_eq!(s.week_points(100), 50);
        assert_eq!(s.week_points(107), 0);
    }
}
