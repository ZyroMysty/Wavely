#![allow(dead_code, unused_imports)]
use std::collections::BTreeMap;

use serde_json::{json, Value};

mod player {
    #[derive(Clone, Debug, Default)]
    pub struct Track {
        pub source: String,
        pub id: String,
        pub title: String,
        pub artist: Option<String>,
        pub artists: Vec<ArtistRef>,
        pub album: Option<String>,
        pub duration: f64,
        pub artwork_url: Option<String>,
        pub path: Option<String>,
    }
    #[derive(Clone, Debug, Default)]
    pub struct ArtistRef {
        pub id: Option<String>,
        pub name: String,
    }
}
mod dedupe {
    include!(concat!(env!("OUT_DIR"), "/dedupe.rs"));
}
mod story_stats {
    include!(concat!(env!("OUT_DIR"), "/story_stats.rs"));
}
mod challenges {
    include!(concat!(env!("OUT_DIR"), "/challenges.rs"));
}
mod account {
    use serde_json::Value;
    include!(concat!(env!("OUT_DIR"), "/account.rs"));
}
mod host {
    include!(concat!(env!("OUT_DIR"), "/host.rs"));
}
mod wavely {
    use crate::player::Track;
    include!(concat!(env!("OUT_DIR"), "/wavely.rs"));
}
mod recap {
    include!(concat!(env!("OUT_DIR"), "/recap.rs"));
}
mod points {
    use crate::{account::fnv_hash, dedupe::SongKey, player::Track};
    use serde::{Deserialize, Serialize};
    use std::collections::{HashMap, HashSet};
    include!(concat!(env!("OUT_DIR"), "/points.rs"));
}
mod story {
    use crate::story_stats::{self as stats, Moment, Range, Stats};
    include!(concat!(env!("OUT_DIR"), "/story.rs"));
    pub fn parts(s: &Stats, discovered: usize) -> Vec<&'static str> {
        slides_for(s, discovered)
    }
    pub fn share(part: u64, total: u64) -> String {
        percent(part, total)
    }
}

use player::{ArtistRef, Track};
use story_stats::{compute, period, Moment, Play, Range, Stats};

// Mittwoch, 9.12.2026 12:00 UTC
const NOW: u64 = 1_796_817_600_000;
const HOUR: i64 = 3_600_000;
const DAY: u64 = 86_400_000;

/// Titel und Künstler, die beim Vereinheitlichen Ärger machen können
const SONGS: &[(&str, &[&str])] = &[
    ("Bohemian Rhapsody (Official Video)", &["Queen"]),
    ("Bohemian Rhapsody", &["Queen"]),
    ("The Weeknd - Blinding Lights [Lyrics]", &["The Weeknd"]),
    ("Stay (feat. Justin Bieber)", &["The Kid LAROI"]),
    ("STAY", &["The Kid LAROI, Justin Bieber"]),
    ("Stay ft. Justin Bieber - Official Music Video", &["The Kid LAROI"]),
    ("Stay [Official Audio] (HD)", &["The Kid LAROI"]),
    ("Hello", &["Adele - Topic"]),
    ("Adele - Hello (Official Music Video)", &["AdeleVEVO"]),
    ("Song (Live)", &["Band"]),
    ("Song (Acoustic)", &["Band"]),
    ("Song - Remix", &["Band"]),
    ("Über den Wolken", &["Reinhard Mey"]),
    ("Uber den Wolken!", &["Reinhard Mey"]),
    ("Don’t Stop Me Now", &["Queen"]),
    ("Don't Stop Me Now - Remastered 2011", &["Queen"]),
    ("Straße der Träume", &["Größe & Mäßigkeit"]),
    ("Señorita", &["Shawn Mendes", "Camila Cabello"]),
    ("Déjà Vu", &["Beyoncé feat. JAY-Z"]),
    ("Ke$ha - TiK ToK", &["Ke$ha"]),
    ("Kill Bill | Lyrics", &["SZA"]),
    ("Kill\u{a0}Bill\u{a0}-\u{a0}Audio", &["SZA"]),
    ("İstanbul (Remix)", &["Tarkan"]),
    ("ΟΔΟΣ ΟΝΕΙΡΩΝ", &["Μάνος Χατζιδάκις"]),
    ("Кино - Группа крови", &["Кино"]),
    ("夜に駆ける (Official Video)", &["YOASOBI"]),
    ("봄날 (Spring Day)", &["BTS (방탄소년단)"]),
    ("तुम ही हो", &["अरिजीत सिंह"]),
    ("Song mit 🎵 Emoji (🔥 Remix)", &["DJ 🔥 Feuer"]),
    ("a ((Official) Video) b", &["X x Y"]),
    ("Klammer (offen", &["Band / Andere; Dritte + Vierte"]),
    ("Zu) früh [Live] (2019 Remaster)", &["Band"]),
    ("Video", &["Band"]),
    ("(Official Video)", &["Band"]),
    ("", &["Band"]),
    ("Ohne Künstler", &[]),
    ("Leerer Name", &[""]),
    ("Defeat. Now", &["The The"]),
    ("Gift", &["Official"]),
    ("Love feat Someone [Prod. Beatmaker]", &["A & B und C and D with E vs. F vs G"]),
    ("Track (with Guest) - Single Edit", &["Main Artist Official"]),
    ("Künstler Eins - Künstler Zwei - Titel", &["Künstler Eins"]),
    ("Titel - Künstler Eins", &["Künstler Eins"]),
    ("Künstler Eins & Gast - Titel", &["Künstler Eins"]),
    ("½ Mensch ² Ⅷ", &["Einstürzende Neubauten"]),
    ("99 Luftballons", &["Nena"]),
    ("  viele   Leerzeichen  ", &["  Band  "]),
    ("Rock & Roll", &["Led Zeppelin"]),
    ("Rock and Roll", &["Led Zeppelin"]),
    ("Señor`s ´Test' ’n", &["the THE band"]),
    ("Lied (feat. Ä, Ö & Ü) - Topic", &["Åse Ørsted"]),
    ("One (featuring Two - Three)", &["Vevo"]),
    ("4K", &["MV"]),
    ("Clean Bandit - Rather Be ft. Jess Glynne [Official Video]", &["Clean Bandit"]),
    ("Clean (Clean)", &["Taylor Swift"]),
    ("Ǆungla ﬁne Ａｂｃ", &["Žižek"]),
    ("Café del Mar (Three 'N One Remix)", &["Energy 52"]),
];

fn song(title: &str, artists: &[&str], i: usize) -> Track {
    let list = artists.iter().map(|a| ArtistRef { id: None, name: a.to_string() }).collect::<Vec<_>>();
    // Abwechselnd mit Künstlerliste und nur mit dem Namen in einem Stück
    let single = list.len() == 1 && i % 2 == 0;
    Track {
        source: "youtube".into(),
        id: format!("id{i}"),
        title: title.into(),
        artist: (!artists.is_empty()).then(|| artists.join(", ")),
        artists: if single { vec![] } else { list },
        duration: 200.0 + (i % 7) as f64 * 3.0,
        ..Default::default()
    }
}

/// Ausgedachte Hörstatistik über 14 Monate (einfacher Zufallsgenerator, immer gleich)
fn plays() -> Vec<Value> {
    let mut x = 12345u64;
    let mut next = |n: u64| {
        x = (x * 1_103_515_245 + 12_345) % 2_147_483_648;
        (x >> 8) % n
    };
    let mut out: Vec<Value> = (0..900u64)
        .map(|i| {
            let s = next(60).min(next(60));
            let sources = ["youtube", "youtube", "youtube", "spotify", "local"];
            // Ungleiche Abstände, damit auch Pausen, Ohrwürmer und verschiedene Tageszeiten vorkommen
            let t = NOW - i * 11 * HOUR as u64 - next(9 * HOUR as u64);
            json!({
                "t": t, "s": 10 + next(290), "d": 180 + s, "src": sources[(s % 5) as usize], "id": format!("s{s}"),
                "title": format!("Lied {s}"), "artist": if s % 9 == 0 { Value::Null } else { json!(format!("Band {}, Gast {}", s % 11, s % 3)) },
                "album": Value::Null, "art": format!("bild{s}"),
            })
        })
        .collect();
    out.sort_by_key(|p| p["t"].as_u64());
    out
}

fn stats_json(s: &Stats) -> Value {
    let artist = |a: &story_stats::ArtistStat| json!([a.name, a.seconds, a.songs, a.art]);
    json!({
        "seconds": s.seconds, "previous": s.previous_seconds, "change": s.change_percent(), "days": s.days, "songs": s.song_count,
        "top": s.top_songs.iter().map(|t| json!([t.play.key(), t.plays, t.seconds])).collect::<Vec<_>>(),
        "weekday": s.top_song_weekday, "artists": s.top_artists.iter().map(artist).collect::<Vec<_>>(),
        "new": s.new_artists.as_ref().map(|l| l.iter().map(artist).collect::<Vec<_>>()),
        "hours": s.hours, "peak": s.peak_hour, "type": s.listener_type.title(), "typeText": s.listener_type.text(),
        "moment": s.moment.as_ref().map(|m| match m {
            Moment::Earworm { song, plays, day } => json!(["earworm", song.key(), plays, day]),
            Moment::Comeback { song, days, plays } => json!(["comeback", song.key(), days, plays]),
        }),
        "sources": s.sources,
    })
}

fn main() {
    let songs: Vec<Value> = SONGS
        .iter()
        .enumerate()
        .map(|(i, (title, artists))| {
            let t = song(title, artists, i);
            let key = dedupe::SongKey::of(&t);
            json!({ "title": title, "artist": t.artist, "artists": t.artists.iter().map(|a| a.name.clone()).collect::<Vec<_>>(), "duration": t.duration,
                "keyTitle": key.title, "keyArtists": key.artists, "id": points::song_id(&t), "firstArtist": wavely::first_artist(&t) })
        })
        .collect();

    let hashes: BTreeMap<&str, String> = ["", "a", "youtube:dQw4w9WgXcQ", "C:\\Musik\\Lied.mp3", "ä🎵ß", "20431|discover"].into_iter().map(|t| (t, account::fnv_hash(t))).collect();
    let (_, this_week) = points::week_start(NOW, 0);
    let weeks: Vec<Value> = (-5..110)
        .map(|i| {
            let key = this_week + i * 7;
            let ids = |friends| challenges::choose(key, friends).iter().map(|t| t.id).collect::<Vec<_>>();
            json!([key, ids(true), ids(false)])
        })
        .collect();
    let templates: Vec<Value> = challenges::TEMPLATES
        .iter()
        .map(|t| json!({ "id": t.id, "title": t.title, "kind": t.kind.key(), "target": t.target, "bonus": t.bonus, "social": t.social, "bonusId": challenges::bonus_id(t, this_week) }))
        .collect();
    // Wochen- und Monatsgrenzen in mehreren Zeitzonen
    let mut periods = Vec::new();
    for (i, offset) in [0, HOUR, 2 * HOUR, -5 * HOUR, 11 * HOUR / 2].into_iter().enumerate() {
        for step in 0..40u64 {
            let now = NOW - i as u64 * 1_234_567 + step * (DAY * 3 + 7 * HOUR as u64 + 59_000);
            let ((week, week_key), (month, month_key)) = (points::week_start(now, offset), points::month_start(now, offset));
            periods.push(json!([now, offset, week, week_key, month, month_key, points::today_start(now, offset)]));
        }
    }

    // Ein ganzer Ablauf: bekannte Songs, neue Songs, Tageslimit, Challenges
    let history = plays();
    let known_plays: Vec<Play> = history.iter().map(Play::from_value).collect();
    let mut known = points::Known::from_plays(&known_plays, NOW, HOUR);
    let mut ledger = points::Ledger::default();
    let mut week = challenges::Week { week_key: this_week, chosen: vec!["discover".into(), "rare_artists".into(), "days".into()], ..Default::default() };
    let mut steps = Vec::new();
    for i in 0..170usize {
        let t = if i < SONGS.len() {
            song(SONGS[i].0, SONGS[i].1, i)
        } else {
            let n = (i * 7) % 130;
            Track { source: ["youtube", "local", "spotify"][i % 3].into(), id: format!("s{n}"), title: format!("Lied {n}"), artist: Some(format!("Band {}", n % 23)), duration: 180.0 + (n % 60) as f64, ..Default::default() }
        };
        let now = NOW + i as u64 * 600_000;
        let rare = known.rare_artist(&t);
        let check = format!("{:?}", points::check_song(&mut ledger, &mut known, &t, now, HOUR, "geraet"));
        week.record(challenges::Kind::Days, &((now as i64 + HOUR) / DAY as i64).to_string());
        if rare {
            if let Some(id) = points::song_id(&t) {
                week.record(challenges::Kind::RareArtists, &id);
            }
        }
        let done: Vec<&str> = week.complete(&mut ledger, now, HOUR, "geraet").iter().map(|t| t.id).collect();
        steps.push(json!([check, rare, done]));
    }
    let end = NOW + 170 * 600_000;
    let s = ledger.summary(end, HOUR);

    let stories: Vec<Value> = [(Range::Month, 0), (Range::Year, HOUR), (Range::All, -5 * HOUR)]
        .into_iter()
        .map(|(range, offset)| {
            let p = period(range, NOW, offset);
            let s = compute(&known_plays, p, offset).unwrap();
            let t = story::texts(&s, range, NOW, offset);
            json!({
                "range": format!("{range:?}"), "offset": offset, "period": [p.since, p.until, p.previous], "stats": stats_json(&s), "slides": story::parts(&s, 3),
                "texts": { "intro": t.intro, "rangeShort": t.range_short, "hours": t.hours, "compare": t.compare, "compareSign": t.compare_sign, "days": t.days,
                    "songValue": t.song_value, "songExtra": t.song_extra, "artistValue": t.artist_value, "artistExtra": t.artist_extra, "typeExtra": t.type_extra,
                    "momentKind": t.moment_kind, "momentText": t.moment_text, "playlistName": t.playlist_name }
            })
        })
        .collect();
    let colors: Vec<Value> = [[230u8, 20, 30], [40, 200, 90], [30, 60, 220], [200, 180, 20], [130, 128, 126], [255, 0, 255]]
        .iter()
        .map(|[r, g, b]| {
            let px: Vec<u8> = (0..20).flat_map(|i| if i % 3 == 0 { [*r, *g, *b, 255] } else { [90, 92, 94, 255] }).collect();
            json!([[r, g, b], story_stats::cover_color(&px)])
        })
        .collect();

    let out = json!({
        "now": NOW, "songs": songs, "hashes": hashes, "weeks": weeks, "templates": templates, "periods": periods,
        "limits": { "newSong": points::NEW_SONG_POINTS, "daily": points::DAILY_NEW_SONGS, "maxWeek": points::MAX_WEEK, "maxMonth": points::MAX_MONTH, "rare": challenges::RARE_MAX_PLAYS },
        "thresholds": ([0.0, 20.0, 29.9, 30.0, 40.0, 60.0, 240.0].map(|l| json!([l, points::threshold(l)]))),
        "plays": history, "playKeys": history.iter().take(30).map(account::play_key).collect::<Vec<_>>(),
        "steps": steps, "ledger": ledger, "week": { "weekKey": week.week_key, "chosen": week.chosen, "progress": week.progress.iter().collect::<BTreeMap<_, _>>() },
        "summary": [s.week, s.month, s.total, s.balance, s.songs_week, s.songs_total, s.week_key, s.month_key],
        "stories": stories, "colors": colors,
        "numbers": ([0u64, 999, 1000, 1234567].map(|n| json!([n, recap::fmt(n)]))),
        "percent": ([[0u64, 100], [1, 1000], [25, 100], [100, 100]].map(|[a, b]| json!([a, b, story::share(a, b)]))),
    });
    println!("{}", serde_json::to_string(&out).unwrap());
}
