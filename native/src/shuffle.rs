//! Smart Shuffle: Zufall, der sich zufälliger anfühlt.
//! - derselbe Künstler nicht direkt hintereinander (wenn möglich ein paar Songs Abstand)
//! - kürzlich gehörte Songs ans Ende (der zuletzt gehörte ganz hinten)
//! - gelikte Songs etwas öfter weiter vorne
//!
//! Ausgeschaltet bleibt es beim echten Zufall (`shuffled`).

use std::collections::HashMap;

use rand::Rng;

use crate::{dedupe::SongKey, player::Track};

/// So viele Songs Abstand zwischen zwei Songs desselben Künstlers (wenn genug andere da sind)
pub const ARTIST_GAP: usize = 3;
/// Gelikte Songs bekommen dieses Gewicht (normale 1.0) – etwas öfter vorne, nicht immer
pub const LIKED_WEIGHT: f64 = 1.6;
/// So weit voraus wird nach einem passenden Künstler gesucht (hält große Listen schnell)
const LOOKAHEAD: usize = 64;

/// Echter Zufall (Smart Shuffle aus)
pub fn shuffled<T>(mut list: Vec<T>) -> Vec<T> {
    use rand::seq::SliceRandom;
    list.shuffle(&mut rand::rng());
    list
}

/// Was Smart Shuffle über die Songs weiß
#[derive(Default)]
pub struct Context {
    /// „quelle:id“ → wie lange her (0 = zuletzt gehört)
    pub recent: HashMap<String, usize>,
    /// „quelle:id“ der gelikten Songs
    pub liked: std::collections::HashSet<String>,
    /// Künstler der Songs direkt davor (z. B. des laufenden Songs), neueste zuletzt
    pub before: Vec<String>,
}

pub fn track_key(t: &Track) -> String {
    format!("{}:{}", t.source, t.id)
}

pub fn artist_of(t: &Track) -> Option<String> {
    SongKey::of(t).main_artist().map(str::to_string)
}

/// So viele der zuletzt gehörten Songs kommen ans Ende
pub const RECENT_COUNT: usize = 50;

/// Reihenfolge nach `first` (dem laufenden bzw. ersten Song): Smart Shuffle mit Kontext, sonst echter Zufall
pub fn order(rest: Vec<Track>, ctx: Option<&mut Context>, first: &Track) -> Vec<Track> {
    match ctx {
        Some(ctx) => {
            ctx.before = artist_of(first).into_iter().collect();
            smart_shuffled(rest, ctx)
        }
        None => shuffled(rest),
    }
}

pub fn smart_shuffled(list: Vec<Track>, ctx: &Context) -> Vec<Track> {
    smart_shuffled_with(list, ctx, &mut rand::rng())
}

pub fn smart_shuffled_with(list: Vec<Track>, ctx: &Context, rng: &mut impl Rng) -> Vec<Track> {
    // Gewichteter Zufall (Efraimidis–Spirakis): Schlüssel u^(1/w), größter zuerst
    let mut fresh: Vec<(f64, Track)> = Vec::new();
    let mut recent: Vec<(usize, Track)> = Vec::new();
    for track in list {
        let key = track_key(&track);
        if let Some(&ago) = ctx.recent.get(&key) {
            recent.push((ago, track));
        } else {
            let weight = if ctx.liked.contains(&key) { LIKED_WEIGHT } else { 1.0 };
            let u: f64 = rng.random_range(f64::EPSILON..1.0);
            fresh.push((u.powf(1.0 / weight), track));
        }
    }
    // Höchstens ein Drittel der Liste nach hinten (sonst wäre bei viel Gehörtem kaum noch Zufall übrig);
    // die zuletzt gehörten bleiben hinten, die übrigen mischen normal mit
    recent.sort_by(|a, b| a.0.cmp(&b.0));
    let limit = (recent.len() + fresh.len()) / 3;
    for (_, track) in recent.split_off(limit.min(recent.len())) {
        let u: f64 = rng.random_range(f64::EPSILON..1.0);
        fresh.push((u, track));
    }
    fresh.sort_by(|a, b| b.0.total_cmp(&a.0));
    // Länger her zuerst, zuletzt gehört ganz hinten
    recent.reverse();

    let mut window = ctx.before.clone();
    let mut out = Vec::new();
    spread(fresh.into_iter().map(|(_, t)| t).collect(), &mut window, &mut out);
    spread(recent.into_iter().map(|(_, t)| t).collect(), &mut window, &mut out);
    out
}

/// Reihenfolge möglichst beibehalten, aber Songs von Künstlern aus den letzten paar Plätzen
/// nach hinten schieben. Geht es nicht anders (fast nur ein Künstler), bleibt der nächste.
fn spread(list: Vec<Track>, window: &mut Vec<String>, out: &mut Vec<Track>) {
    let mut rest: Vec<(Option<String>, Track)> = list.into_iter().map(|t| (artist_of(&t), t)).collect();
    let mut counts: HashMap<String, usize> = HashMap::new();
    for (a, _) in &rest {
        if let Some(a) = a {
            *counts.entry(a.clone()).or_default() += 1;
        }
    }
    // Abstand nur so groß, wie es die Zahl der Künstler und der häufigste Künstler erlauben
    let n = rest.len();
    let most = counts.values().copied().max().unwrap_or(0);
    let by_most = if most > 1 { (n.saturating_sub(1) / (most - 1)).saturating_sub(1) } else { ARTIST_GAP };
    let gap = ARTIST_GAP.min(counts.len().saturating_sub(1)).min(by_most).max(1);
    rest.reverse(); // vom Ende her entnehmen geht schneller
    while !rest.is_empty() {
        let recent = &window[window.len().saturating_sub(gap)..];
        let n = rest.len();
        let free = |a: &String| !recent.contains(a);
        // Künstler mit so vielen übrigen Songs, dass der Abstand sonst nicht mehr reicht, zuerst
        let urgent = counts
            .iter()
            .filter(|(a, &c)| c > 1 && c * (gap + 1) >= n && free(a))
            .max_by_key(|(_, &c)| c)
            .map(|(a, _)| a.clone());
        let pick = match urgent {
            Some(u) => (0..n).rev().find(|&i| rest[i].0.as_ref() == Some(&u)).unwrap_or(n - 1),
            None => (0..LOOKAHEAD.min(n))
                .map(|k| n - 1 - k)
                .find(|&i| rest[i].0.as_ref().is_none_or(|a| free(a)))
                .unwrap_or(n - 1),
        };
        let (artist, track) = rest.remove(pick);
        if let Some(a) = &artist {
            if let Some(c) = counts.get_mut(a) {
                *c -= 1;
            }
        }
        window.push(artist.unwrap_or_default());
        out.push(track);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::player::ArtistRef;
    use rand::{rngs::StdRng, SeedableRng};

    fn track(id: &str, artist: &str) -> Track {
        Track {
            source: "youtube".into(),
            id: id.into(),
            title: format!("Song {id}"),
            artist: Some(artist.into()),
            artists: vec![ArtistRef { id: None, name: artist.into() }],
            duration: 180.0,
            ..Default::default()
        }
    }

    fn artists(list: &[Track]) -> Vec<String> {
        list.iter().map(|t| artist_of(t).unwrap_or_default()).collect()
    }

    /// Mindestabstand zwischen gleichen Künstlern
    fn min_gap(list: &[Track]) -> usize {
        let a = artists(list);
        let mut best = usize::MAX;
        for i in 0..a.len() {
            for j in i + 1..a.len() {
                if a[i] == a[j] {
                    best = best.min(j - i);
                    break;
                }
            }
        }
        best
    }

    #[test]
    fn keeps_all_tracks() {
        let list: Vec<Track> = (0..50).map(|i| track(&i.to_string(), &format!("A{}", i % 7))).collect();
        let out = smart_shuffled_with(list.clone(), &Context::default(), &mut StdRng::seed_from_u64(1));
        let mut ids: Vec<String> = out.iter().map(|t| t.id.clone()).collect();
        ids.sort();
        let mut expected: Vec<String> = list.iter().map(|t| t.id.clone()).collect();
        expected.sort();
        assert_eq!(ids, expected);
    }

    #[test]
    fn artists_have_a_gap() {
        // 5 Künstler mit je 6 Songs: Abstand von 3 Plätzen (gleicher Künstler frühestens als 4.) möglich
        let list: Vec<Track> = (0..30).map(|i| track(&i.to_string(), &format!("Artist {}", i / 6))).collect();
        for seed in 0..300 {
            let out = smart_shuffled_with(list.clone(), &Context::default(), &mut StdRng::seed_from_u64(seed));
            assert!(min_gap(&out) > ARTIST_GAP, "Abstand zu klein bei seed {seed}: {:?}", artists(&out));
        }
    }

    #[test]
    fn two_artists_never_back_to_back() {
        let list: Vec<Track> = (0..20).map(|i| track(&i.to_string(), if i % 2 == 0 { "A" } else { "B" })).collect();
        for seed in 0..20 {
            let out = smart_shuffled_with(list.clone(), &Context::default(), &mut StdRng::seed_from_u64(seed));
            assert!(min_gap(&out) >= 2, "{:?}", artists(&out));
        }
    }

    #[test]
    fn dominant_artist_not_back_to_back() {
        // Ein Drittel der Songs vom selben Künstler, der Rest von verschiedenen
        let list: Vec<Track> =
            (0..30).map(|i| track(&i.to_string(), &if i < 10 { "Main".to_string() } else { format!("Other {i}") })).collect();
        for seed in 0..100 {
            let out = smart_shuffled_with(list.clone(), &Context::default(), &mut StdRng::seed_from_u64(seed));
            assert!(min_gap(&out) >= 2, "{:?}", artists(&out));
        }
    }

    #[test]
    fn large_library_is_fast() {
        let list: Vec<Track> = (0..10_000).map(|i| track(&i.to_string(), &format!("A{}", i % 1500))).collect();
        let start = std::time::Instant::now();
        let out = smart_shuffled_with(list, &Context::default(), &mut StdRng::seed_from_u64(9));
        assert_eq!(out.len(), 10_000);
        assert!(start.elapsed().as_secs_f64() < 5.0, "{:?}", start.elapsed());
    }

    #[test]
    fn one_artist_still_works() {
        let list: Vec<Track> = (0..10).map(|i| track(&i.to_string(), "Solo")).collect();
        let out = smart_shuffled_with(list, &Context::default(), &mut StdRng::seed_from_u64(3));
        assert_eq!(out.len(), 10);
    }

    #[test]
    fn respects_artist_before() {
        // Der laufende Song ist von A → als Nächstes nicht gleich wieder A
        let list: Vec<Track> = (0..12).map(|i| track(&i.to_string(), &format!("A{}", i % 4))).collect();
        let ctx = Context { before: vec!["a0".into()], ..Default::default() };
        for seed in 0..30 {
            let out = smart_shuffled_with(list.clone(), &ctx, &mut StdRng::seed_from_u64(seed));
            assert_ne!(artist_of(&out[0]).as_deref(), Some("a0"));
        }
    }

    #[test]
    fn recent_tracks_go_to_the_end() {
        let list: Vec<Track> = (0..20).map(|i| track(&i.to_string(), &format!("A{i}"))).collect();
        let mut ctx = Context::default();
        // 3 zuletzt, 7 davor, 12 noch früher
        ctx.recent.insert("youtube:3".into(), 0);
        ctx.recent.insert("youtube:7".into(), 1);
        ctx.recent.insert("youtube:12".into(), 2);
        for seed in 0..30 {
            let out = smart_shuffled_with(list.clone(), &ctx, &mut StdRng::seed_from_u64(seed));
            let tail: Vec<&str> = out[17..].iter().map(|t| t.id.as_str()).collect();
            assert_eq!(tail, vec!["12", "7", "3"]);
        }
    }

    #[test]
    fn liked_tracks_tend_to_be_earlier() {
        let list: Vec<Track> = (0..40).map(|i| track(&i.to_string(), &format!("A{i}"))).collect();
        let mut ctx = Context::default();
        for i in 0..20 {
            ctx.liked.insert(format!("youtube:{i}"));
        }
        let mut rng = StdRng::seed_from_u64(7);
        let (mut liked_pos, mut other_pos) = (0usize, 0usize);
        for _ in 0..200 {
            let out = smart_shuffled_with(list.clone(), &ctx, &mut rng);
            for (pos, t) in out.iter().enumerate() {
                if ctx.liked.contains(&track_key(t)) {
                    liked_pos += pos;
                } else {
                    other_pos += pos;
                }
            }
        }
        // Gelikte im Schnitt deutlich weiter vorne, aber nicht alle zuerst
        assert!(liked_pos * 10 < other_pos * 8, "liked {liked_pos} other {other_pos}");
        assert!(liked_pos * 10 > other_pos * 3, "zu stark: liked {liked_pos} other {other_pos}");
    }
}
