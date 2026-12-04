//! Zahlen für die Rückblick-Story „Dein Sound“ (siehe story.rs): reine Berechnung aus der
//! Hörstatistik (`stats/plays.jsonl`), ohne Oberfläche – darum gut testbar.

use std::collections::{HashMap, HashSet};

use serde_json::Value;

const DAY: u64 = 86_400_000;
/// So lange nicht gehört, damit es als „Comeback“ zählt
pub const COMEBACK_GAP: u64 = 60 * DAY;

/// Ein gehörter Song (eine Zeile aus plays.jsonl)
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Play {
    /// Beginn (Unix-Millisekunden)
    pub t: u64,
    /// Gehörte Sekunden
    pub s: u64,
    pub src: String,
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: Option<String>,
    pub art: Option<String>,
    /// Länge des Songs in Sekunden
    pub d: f64,
}

impl Play {
    pub fn from_value(v: &Value) -> Self {
        Self {
            t: v["t"].as_u64().unwrap_or(0),
            s: v["s"].as_u64().unwrap_or(0),
            src: v["src"].as_str().unwrap_or("youtube").to_string(),
            id: v["id"].as_str().map(str::to_string).unwrap_or_else(|| v["id"].to_string()),
            title: v["title"].as_str().unwrap_or("").to_string(),
            artist: v["artist"].as_str().unwrap_or("").to_string(),
            album: v["album"].as_str().map(str::to_string),
            art: v["art"].as_str().map(str::to_string),
            d: v["d"].as_f64().unwrap_or(0.0),
        }
    }

    pub fn key(&self) -> String {
        format!("{}:{}", self.src, self.id)
    }

    /// Erster Künstler (wie im Rückblick: „A, B“ zählt für A)
    pub fn main_artist(&self) -> String {
        self.artist.split(',').next().unwrap_or("").trim().to_string()
    }

    pub fn track(&self) -> crate::player::Track {
        crate::player::Track {
            path: (self.src == "local").then(|| self.id.clone()),
            source: self.src.clone(),
            id: self.id.clone(),
            title: self.title.clone(),
            artist: (!self.artist.is_empty()).then(|| self.artist.clone()),
            album: self.album.clone(),
            artwork_url: self.art.clone(),
            duration: self.d,
            ..Default::default()
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Range {
    Month,
    Year,
    All,
}

impl Range {
    pub fn parse(id: &str) -> Self {
        match id {
            "year" => Range::Year,
            "all" => Range::All,
            // Auch „7 Tage“: dafür gibt es zu wenig Daten, die Story zeigt dann 30 Tage
            _ => Range::Month,
        }
    }
}

/// Zeitraum der Story und der Vergleichszeitraum davor (Unix-Millisekunden, `until` exklusiv)
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Period {
    pub since: u64,
    pub until: u64,
    pub previous: Option<(u64, u64)>,
}

/// Zeitraum zu `range` am Zeitpunkt `now` (Ortszeit: `offset` ms vor UTC)
pub fn period(range: Range, now: u64, offset: i64) -> Period {
    match range {
        Range::Month => {
            let since = now.saturating_sub(30 * DAY);
            Period { since, until: now + 1, previous: Some((since.saturating_sub(30 * DAY), since)) }
        }
        Range::Year => {
            let today = (now as i64 + offset).div_euclid(DAY as i64);
            let (year, _, _) = crate::host::civil_from_days(today);
            let start = |y: i64| (crate::host::days_from_civil(y, 1, 1) * DAY as i64 - offset).max(0) as u64;
            let since = start(year);
            let last = start(year - 1);
            // Gleich lange Spanne im Vorjahr (1. Januar bis „heute“ vor einem Jahr)
            Period { since, until: now + 1, previous: Some((last, (last + (now - since)).min(since))) }
        }
        Range::All => Period { since: 0, until: now + 1, previous: None },
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct SongStat {
    pub play: Play,
    pub plays: u64,
    pub seconds: u64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct ArtistStat {
    pub name: String,
    pub seconds: u64,
    pub songs: usize,
    /// Cover des meistgehörten Songs dieses Künstlers
    pub art: Option<String>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ListenerType {
    EarlyBird,
    DayTime,
    Evening,
    NightOwl,
    AllDay,
}

impl ListenerType {
    pub fn title(self) -> &'static str {
        match self {
            ListenerType::EarlyBird => "Frühaufsteher",
            ListenerType::DayTime => "Tagträumer",
            ListenerType::Evening => "Feierabend-Hörer",
            ListenerType::NightOwl => "Nachteule",
            ListenerType::AllDay => "Rund um die Uhr",
        }
    }

    pub fn text(self) -> &'static str {
        match self {
            ListenerType::EarlyBird => "Du startest mit Musik in den Tag – am meisten hörst du morgens.",
            ListenerType::DayTime => "Musik begleitet dich durch den Tag – am meisten hörst du tagsüber.",
            ListenerType::Evening => "Nach Feierabend drehst du auf – am meisten hörst du abends.",
            ListenerType::NightOwl => "Deine Musik läuft, wenn andere schlafen – am meisten hörst du nachts.",
            ListenerType::AllDay => "Bei dir läuft zu jeder Tageszeit Musik.",
        }
    }
}

/// Besonderer Moment: ein Song an einem Tag rauf und runter, oder nach langer Pause wieder gehört
#[derive(Clone, Debug, PartialEq)]
pub enum Moment {
    /// Song, Plays an diesem Tag, Tag (Tage seit 1970, Ortszeit)
    Earworm { song: Play, plays: u64, day: i64 },
    /// Song, Tage ohne ihn, Plays im Zeitraum
    Comeback { song: Play, days: u64, plays: u64 },
}

#[derive(Clone, Debug)]
pub struct Stats {
    pub seconds: u64,
    /// Hörzeit im Zeitraum davor (None: kein Vergleich möglich)
    pub previous_seconds: Option<u64>,
    pub days: usize,
    pub song_count: usize,
    pub top_songs: Vec<SongStat>,
    /// Wochentag (0 = Montag) mit den meisten Plays des Top-Songs
    pub top_song_weekday: usize,
    pub top_artists: Vec<ArtistStat>,
    pub artist_count: usize,
    /// Zum ersten Mal gehörte Künstler (None: kein Vergleich möglich, z. B. „Insgesamt“)
    pub new_artists: Option<Vec<ArtistStat>>,
    /// Sekunden je Stunde (Ortszeit)
    pub hours: [u64; 24],
    pub peak_hour: usize,
    pub listener_type: ListenerType,
    pub moment: Option<Moment>,
    /// Hörzeit je Quelle, größte zuerst
    pub sources: Vec<(String, u64)>,
}

impl Stats {
    pub fn minutes(&self) -> u64 {
        self.seconds / 60
    }

    /// Veränderung zur Hörzeit davor in Prozent (gerundet)
    pub fn change_percent(&self) -> Option<i64> {
        let prev = self.previous_seconds.filter(|p| *p > 0)?;
        Some(((self.seconds as f64 - prev as f64) * 100.0 / prev as f64).round() as i64)
    }

    /// Quellen-Folie nur, wenn wirklich aus mehr als einer Quelle gehört wurde
    pub fn several_sources(&self) -> bool {
        self.sources.iter().filter(|(_, s)| *s > 0).count() > 1
    }
}

fn local_day(t: u64, offset: i64) -> i64 {
    (t as i64 + offset).div_euclid(DAY as i64)
}

/// 0 = Montag (1970-01-01 war ein Donnerstag)
pub fn weekday(day: i64) -> usize {
    (day + 3).rem_euclid(7) as usize
}

pub fn listener_type(hours: &[u64; 24]) -> ListenerType {
    let total: u64 = hours.iter().sum();
    if total == 0 {
        return ListenerType::AllDay;
    }
    let sum = |range: &[usize]| range.iter().map(|h| hours[*h]).sum::<u64>();
    let buckets = [
        (ListenerType::NightOwl, sum(&[22, 23, 0, 1, 2, 3, 4])),
        (ListenerType::EarlyBird, sum(&[5, 6, 7, 8, 9])),
        (ListenerType::DayTime, sum(&[10, 11, 12, 13, 14, 15, 16])),
        (ListenerType::Evening, sum(&[17, 18, 19, 20, 21])),
    ];
    let (kind, best) = buckets.iter().copied().max_by_key(|(_, s)| *s).unwrap();
    // Kein Zeitraum sticht heraus
    if (best as f64) < total as f64 * 0.35 {
        ListenerType::AllDay
    } else {
        kind
    }
}

/// Alle Zahlen der Story. `plays`: die ganze Hörstatistik (auch vor dem Zeitraum, für „Neu
/// entdeckt“, „Comeback“ und den Vergleich). None, wenn im Zeitraum nichts gehört wurde.
pub fn compute(plays: &[Play], period: Period, offset: i64) -> Option<Stats> {
    let inside: Vec<&Play> = plays.iter().filter(|p| p.t >= period.since && p.t < period.until).collect();
    if inside.is_empty() {
        return None;
    }
    let mut seconds = 0u64;
    let mut songs: HashMap<String, SongStat> = HashMap::new();
    let mut artists: HashMap<String, (ArtistStat, HashSet<String>)> = HashMap::new();
    let mut sources: HashMap<String, u64> = HashMap::new();
    let mut hours = [0u64; 24];
    let mut days: HashSet<i64> = HashSet::new();
    let mut per_day: HashMap<(String, i64), u64> = HashMap::new();
    for p in &inside {
        seconds += p.s;
        let key = p.key();
        let song = songs.entry(key.clone()).or_insert_with(|| SongStat { play: (*p).clone(), plays: 0, seconds: 0 });
        song.plays += 1;
        song.seconds += p.s;
        let name = p.main_artist();
        if !name.is_empty() {
            let entry = artists
                .entry(name.to_lowercase())
                .or_insert_with(|| (ArtistStat { name: name.clone(), seconds: 0, songs: 0, art: None }, HashSet::new()));
            entry.0.seconds += p.s;
            entry.1.insert(key.clone());
        }
        *sources.entry(p.src.clone()).or_default() += p.s;
        let local = p.t as i64 + offset;
        hours[(local.rem_euclid(DAY as i64) / 3_600_000) as usize] += p.s;
        let day = local_day(p.t, offset);
        days.insert(day);
        *per_day.entry((key, day)).or_default() += 1;
    }

    let mut top_songs: Vec<SongStat> = songs.into_values().collect();
    top_songs.sort_by(|a, b| b.plays.cmp(&a.plays).then(b.seconds.cmp(&a.seconds)).then(a.play.title.cmp(&b.play.title)));

    // Bild eines Künstlers: Cover seines meistgehörten Songs
    for song in &top_songs {
        let name = song.play.main_artist().to_lowercase();
        if let Some(a) = artists.get_mut(&name) {
            if a.0.art.is_none() {
                a.0.art = song.play.art.clone();
            }
        }
    }
    let artist_count = artists.len();
    let mut top_artists: Vec<ArtistStat> = artists
        .into_values()
        .map(|(mut a, songs)| {
            a.songs = songs.len();
            a
        })
        .collect();
    top_artists.sort_by(|a, b| b.seconds.cmp(&a.seconds).then(a.name.cmp(&b.name)));

    let top_key = top_songs[0].play.key();
    let mut weekdays = [0u64; 7];
    for p in inside.iter().filter(|p| p.key() == top_key) {
        weekdays[weekday(local_day(p.t, offset))] += 1;
    }
    let top_song_weekday = (0..7).max_by_key(|d| (weekdays[*d], std::cmp::Reverse(*d))).unwrap_or(0);

    let previous_seconds =
        period.previous.map(|(from, to)| plays.iter().filter(|p| p.t >= from && p.t < to).map(|p| p.s).sum::<u64>());

    // Neu entdeckt: vor dem Zeitraum nie gehört (nur, wenn es davor überhaupt Daten gibt)
    let before: Vec<&Play> = plays.iter().filter(|p| p.t < period.since).collect();
    let new_artists = (period.since > 0 && !before.is_empty()).then(|| {
        let known: HashSet<String> = before.iter().map(|p| p.main_artist().to_lowercase()).collect();
        top_artists.iter().filter(|a| !known.contains(&a.name.to_lowercase())).cloned().collect::<Vec<_>>()
    });

    let peak_hour = (0..24).max_by_key(|h| (hours[*h], std::cmp::Reverse(*h))).unwrap_or(0);
    let mut sources: Vec<(String, u64)> = sources.into_iter().collect();
    sources.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));

    Some(Stats {
        seconds,
        previous_seconds,
        days: days.len(),
        song_count: top_songs.len(),
        moment: moment(plays, &top_songs, &per_day, period),
        top_songs,
        top_song_weekday,
        top_artists,
        artist_count,
        new_artists,
        listener_type: listener_type(&hours),
        hours,
        peak_hour,
        sources,
    })
}

/// Ohrwurm (mindestens 3× an einem Tag), sonst Comeback, sonst ein kleinerer Ohrwurm (2×)
fn moment(plays: &[Play], top: &[SongStat], per_day: &HashMap<(String, i64), u64>, period: Period) -> Option<Moment> {
    let earworm = per_day
        .iter()
        .max_by(|a, b| a.1.cmp(b.1).then(b.0 .1.cmp(&a.0 .1)).then(b.0 .0.cmp(&a.0 .0)))
        .map(|((key, day), n)| (key.clone(), *day, *n));
    let song_of = |key: &str| top.iter().find(|s| s.play.key() == key);
    if let Some((key, day, n)) = &earworm {
        if *n >= 3 {
            if let Some(s) = song_of(key) {
                return Some(Moment::Earworm { song: s.play.clone(), plays: *n, day: *day });
            }
        }
    }
    // Comeback: größte Pause vor einem Play im Zeitraum
    let mut times: HashMap<String, Vec<u64>> = HashMap::new();
    for p in plays.iter().filter(|p| p.t < period.until) {
        times.entry(p.key()).or_default().push(p.t);
    }
    let mut best: Option<(u64, &SongStat)> = None;
    for song in top {
        let Some(list) = times.get_mut(&song.play.key()) else { continue };
        list.sort_unstable();
        let gap = list
            .windows(2)
            .filter(|w| w[1] >= period.since)
            .map(|w| w[1] - w[0])
            .max()
            .unwrap_or(0);
        if gap >= COMEBACK_GAP && best.is_none_or(|(g, _)| gap > g) {
            best = Some((gap, song));
        }
    }
    if let Some((gap, song)) = best {
        return Some(Moment::Comeback { song: song.play.clone(), days: gap / DAY, plays: song.plays });
    }
    match earworm {
        Some((key, day, n)) if n >= 2 => song_of(&key).map(|s| Moment::Earworm { song: s.play.clone(), plays: n, day }),
        _ => None,
    }
}

/// Hintergrundfarbe einer Folie aus einem Cover: kräftigster Farbton, so dunkel, dass weiße
/// Schrift gut lesbar bleibt. `pixels`: RGBA.
pub fn cover_color(pixels: &[u8]) -> Option<(u8, u8, u8)> {
    // Farbtöne in 24 Fächer sortieren, nach Sättigung gewichtet
    let mut bins = [(0f64, 0f64, 0f64, 0f64); 24];
    let mut any = false;
    for px in pixels.chunks_exact(4) {
        if px[3] < 128 {
            continue;
        }
        let (r, g, b) = (px[0] as f64 / 255.0, px[1] as f64 / 255.0, px[2] as f64 / 255.0);
        let (h, s, v) = hsv(r, g, b);
        // Fast Grau/Schwarz/Weiß zählt kaum
        let weight = s * s * v + 0.01;
        let bin = &mut bins[((h / 15.0) as usize).min(23)];
        bin.0 += r * weight;
        bin.1 += g * weight;
        bin.2 += b * weight;
        bin.3 += weight;
        any = true;
    }
    if !any {
        return None;
    }
    let best = bins.iter().max_by(|a, b| a.3.total_cmp(&b.3))?;
    let (h, s, _) = hsv(best.0 / best.3, best.1 / best.3, best.2 / best.3);
    // Schwarzweiß-Cover: lieber eine Ersatzfarbe als Grau
    if s < 0.15 {
        return None;
    }
    // Dunkel und satt genug für weiße Schrift
    let (r, g, b) = rgb(h, s.clamp(0.0, 0.85), 0.42);
    Some(((r * 255.0).round() as u8, (g * 255.0).round() as u8, (b * 255.0).round() as u8))
}

fn hsv(r: f64, g: f64, b: f64) -> (f64, f64, f64) {
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let d = max - min;
    let h = if d == 0.0 {
        0.0
    } else if max == r {
        60.0 * ((g - b) / d).rem_euclid(6.0)
    } else if max == g {
        60.0 * ((b - r) / d + 2.0)
    } else {
        60.0 * ((r - g) / d + 4.0)
    };
    (h, if max == 0.0 { 0.0 } else { d / max }, max)
}

fn rgb(h: f64, s: f64, v: f64) -> (f64, f64, f64) {
    let c = v * s;
    let x = c * (1.0 - ((h / 60.0).rem_euclid(2.0) - 1.0).abs());
    let (r, g, b) = match (h / 60.0) as u32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    let m = v - c;
    (r + m, g + m, b + m)
}

#[cfg(test)]
mod tests {
    use super::*;

    const H: u64 = 3_600_000;
    /// Montag, 2. November 2026, 0 Uhr UTC
    const MON: u64 = 1_793_577_600_000;

    fn play(t: u64, s: u64, id: &str, artist: &str) -> Play {
        Play { t, s, src: "youtube".into(), id: id.into(), title: format!("Song {id}"), artist: artist.into(), ..Default::default() }
    }

    fn month(now: u64) -> Period {
        period(Range::Month, now, 0)
    }

    #[test]
    fn monday_is_monday() {
        assert_eq!(weekday(local_day(MON, 0)), 0);
        assert_eq!(weekday(local_day(MON + 4 * DAY + 5 * H, 0)), 4);
    }

    #[test]
    fn empty_period_gives_nothing() {
        let now = MON + 100 * DAY;
        assert!(compute(&[play(MON, 200, "a", "A")], month(now), 0).is_none());
    }

    #[test]
    fn listening_time_and_comparison() {
        let now = MON + 60 * DAY;
        let plays = vec![
            // Zeitraum davor: 10 Minuten
            play(now - 45 * DAY, 600, "a", "A"),
            // Im Zeitraum: 15 Minuten an zwei Tagen
            play(now - 10 * DAY, 300, "a", "A"),
            play(now - 10 * DAY + H, 300, "b", "B"),
            play(now - 2 * DAY, 300, "a", "A"),
        ];
        let stats = compute(&plays, month(now), 0).unwrap();
        assert_eq!(stats.seconds, 900);
        assert_eq!(stats.minutes(), 15);
        assert_eq!(stats.previous_seconds, Some(600));
        assert_eq!(stats.change_percent(), Some(50));
        assert_eq!(stats.days, 2);
        assert_eq!(stats.song_count, 2);
    }

    #[test]
    fn no_comparison_without_previous_data() {
        let now = MON + 60 * DAY;
        let stats = compute(&[play(now - DAY, 300, "a", "A")], month(now), 0).unwrap();
        assert_eq!(stats.previous_seconds, Some(0));
        assert_eq!(stats.change_percent(), None);
        let all = compute(&[play(now - DAY, 300, "a", "A")], period(Range::All, now, 0), 0).unwrap();
        assert_eq!(all.previous_seconds, None);
        assert!(all.new_artists.is_none());
    }

    #[test]
    fn top_songs_by_plays_and_artists_by_time() {
        let now = MON + 60 * DAY;
        let mut plays = Vec::new();
        // „x“ dreimal kurz, „y“ zweimal lang
        for i in 0..3 {
            plays.push(play(now - DAY - i * H, 30, "x", "Kurz"));
        }
        for i in 0..2 {
            plays.push(play(now - 3 * DAY - i * H, 400, "y", "Lang, Gast"));
        }
        plays.push(play(now - 4 * DAY, 100, "z", "Lang"));
        let stats = compute(&plays, month(now), 0).unwrap();
        let ids: Vec<&str> = stats.top_songs.iter().map(|s| s.play.id.as_str()).collect();
        assert_eq!(ids, ["x", "y", "z"]);
        assert_eq!(stats.top_songs[0].plays, 3);
        // „Lang, Gast“ zählt für „Lang“
        assert_eq!(stats.top_artists[0].name, "Lang");
        assert_eq!(stats.top_artists[0].seconds, 900);
        assert_eq!(stats.top_artists[0].songs, 2);
        assert_eq!(stats.top_artists[1].name, "Kurz");
        assert_eq!(stats.artist_count, 2);
    }

    #[test]
    fn artist_image_is_cover_of_top_song() {
        let now = MON + 60 * DAY;
        let mut a = play(now - DAY, 100, "a", "K");
        a.art = Some("klein".into());
        let mut b = play(now - DAY + H, 100, "b", "K");
        b.art = Some("gross".into());
        let mut b2 = b.clone();
        b2.t += H;
        let stats = compute(&[a, b, b2], month(now), 0).unwrap();
        assert_eq!(stats.top_artists[0].art.as_deref(), Some("gross"));
    }

    #[test]
    fn newly_discovered_artists() {
        let now = MON + 100 * DAY;
        let plays = vec![
            play(now - 80 * DAY, 100, "old", "Alt"),
            play(now - 5 * DAY, 100, "old", "alt"),
            play(now - 4 * DAY, 500, "n1", "Neu Eins"),
            play(now - 3 * DAY, 200, "n2", "Neu Zwei"),
        ];
        let stats = compute(&plays, month(now), 0).unwrap();
        let names: Vec<String> = stats.new_artists.unwrap().into_iter().map(|a| a.name).collect();
        assert_eq!(names, ["Neu Eins", "Neu Zwei"]);
        // Ohne Daten vor dem Zeitraum ist nichts „neu“
        let fresh = compute(&plays[1..], month(now), 0).unwrap();
        assert!(fresh.new_artists.is_none());
    }

    #[test]
    fn listener_types() {
        let mut hours = [0u64; 24];
        hours[23] = 100;
        hours[1] = 100;
        hours[12] = 50;
        assert_eq!(listener_type(&hours), ListenerType::NightOwl);
        let mut hours = [0u64; 24];
        hours[7] = 10;
        assert_eq!(listener_type(&hours), ListenerType::EarlyBird);
        let mut hours = [0u64; 24];
        hours[19] = 10;
        hours[8] = 4;
        assert_eq!(listener_type(&hours), ListenerType::Evening);
        assert_eq!(listener_type(&[10; 24]), ListenerType::AllDay);
        assert_eq!(listener_type(&[0; 24]), ListenerType::AllDay);
    }

    #[test]
    fn hours_use_local_time() {
        let now = MON + 60 * DAY;
        let day = MON + 50 * DAY;
        // 22 Uhr UTC = 23 Uhr bei +1 Stunde
        let stats = compute(&[play(day + 22 * H, 100, "a", "A")], period(Range::Month, now, H as i64), H as i64).unwrap();
        assert_eq!(stats.peak_hour, 23);
        assert_eq!(stats.hours[23], 100);
        assert_eq!(stats.listener_type, ListenerType::NightOwl);
    }

    #[test]
    fn top_song_weekday() {
        let now = MON + 60 * DAY;
        let friday = MON + 46 * DAY; // 46 = 6 Wochen + 4 Tage → Freitag
        let plays = vec![
            play(friday + 10 * H, 100, "a", "A"),
            play(friday + 7 * DAY + 10 * H, 100, "a", "A"),
            play(friday + 3 * DAY + 10 * H, 100, "a", "A"),
        ];
        let stats = compute(&plays, month(now), 0).unwrap();
        assert_eq!(stats.top_song_weekday, 4);
    }

    #[test]
    fn earworm_needs_three_plays_a_day() {
        let now = MON + 60 * DAY;
        let day = MON + 50 * DAY;
        let plays = vec![
            play(day + H, 100, "ohr", "A"),
            play(day + 2 * H, 100, "ohr", "A"),
            play(day + 3 * H, 100, "ohr", "A"),
            play(day + DAY, 100, "b", "B"),
        ];
        let stats = compute(&plays, month(now), 0).unwrap();
        match stats.moment {
            Some(Moment::Earworm { song, plays, day: d }) => {
                assert_eq!(song.id, "ohr");
                assert_eq!(plays, 3);
                assert_eq!(d, local_day(day, 0));
            }
            other => panic!("kein Ohrwurm: {other:?}"),
        }
    }

    #[test]
    fn comeback_after_long_pause() {
        let now = MON + 200 * DAY;
        let plays = vec![
            play(now - 150 * DAY, 100, "back", "A"),
            play(now - 3 * DAY, 100, "back", "A"),
            play(now - 2 * DAY, 100, "x", "B"),
            play(now - 2 * DAY + H, 100, "x", "B"),
        ];
        let stats = compute(&plays, month(now), 0).unwrap();
        match stats.moment {
            Some(Moment::Comeback { song, days, plays }) => {
                assert_eq!(song.id, "back");
                assert_eq!(days, 147);
                assert_eq!(plays, 1);
            }
            other => panic!("kein Comeback: {other:?}"),
        }
    }

    #[test]
    fn small_earworm_or_nothing() {
        let now = MON + 60 * DAY;
        let day = MON + 50 * DAY;
        let two = vec![play(day + H, 100, "a", "A"), play(day + 2 * H, 100, "a", "A")];
        assert!(matches!(compute(&two, month(now), 0).unwrap().moment, Some(Moment::Earworm { plays: 2, .. })));
        let one = vec![play(day + H, 100, "a", "A"), play(day + DAY, 100, "b", "B")];
        assert!(compute(&one, month(now), 0).unwrap().moment.is_none());
    }

    #[test]
    fn sources_only_count_when_several() {
        let now = MON + 60 * DAY;
        let mut sc = play(now - DAY, 100, "s", "S");
        sc.src = "soundcloud".into();
        let one = compute(&[play(now - DAY, 300, "a", "A")], month(now), 0).unwrap();
        assert!(!one.several_sources());
        let two = compute(&[play(now - DAY, 300, "a", "A"), sc], month(now), 0).unwrap();
        assert!(two.several_sources());
        assert_eq!(two.sources[0], ("youtube".to_string(), 300));
        assert_eq!(two.sources[1], ("soundcloud".to_string(), 100));
    }

    #[test]
    fn year_period_and_previous_year() {
        // 4. Dezember 2026, 12 Uhr UTC
        let now = (crate::host::days_from_civil(2026, 12, 4) * DAY as i64) as u64 + 12 * H;
        let p = period(Range::Year, now, 0);
        assert_eq!(p.since, (crate::host::days_from_civil(2026, 1, 1) * DAY as i64) as u64);
        let (from, to) = p.previous.unwrap();
        assert_eq!(from, (crate::host::days_from_civil(2025, 1, 1) * DAY as i64) as u64);
        assert_eq!(to, from + (now - p.since));
        assert!(to <= p.since);
    }

    #[test]
    fn cover_color_picks_strong_hue_and_stays_dark() {
        // Viel Grau, etwas kräftiges Rot
        let mut pixels = Vec::new();
        for _ in 0..90 {
            pixels.extend_from_slice(&[128, 128, 128, 255]);
        }
        for _ in 0..10 {
            pixels.extend_from_slice(&[230, 20, 30, 255]);
        }
        let (r, g, b) = cover_color(&pixels).unwrap();
        assert!(r > g && r > b, "rot erwartet: {r},{g},{b}");
        assert!(r <= 110, "zu hell für weiße Schrift: {r}");
        assert!(cover_color(&[0, 0, 0, 0]).is_none());
        assert!(cover_color(&[200, 200, 200, 255, 20, 20, 20, 255]).is_none(), "grau → Ersatzfarbe");
    }
}
