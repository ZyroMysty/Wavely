//! Spamschutz für Freunde: Songs, Playlists und Einladungen dürfen nicht beliebig oft
//! hintereinander an dieselbe Person gehen.
//!
//! Zweifach geprüft:
//! - beim Senden (`Limiter::check`), damit man eine verständliche Meldung bekommt,
//! - beim Empfangen (`filter_incoming`), damit auch eine veränderte App niemanden zuspammen kann:
//!   Was über die Grenze geht, wird still gelöscht und nicht gemeldet.

use std::collections::HashMap;

/// Eine Grenze: höchstens `max` Nachrichten in `window` ms
#[derive(Clone, Copy, Debug)]
pub struct Limit {
    pub max: usize,
    pub window: u64,
}

const MINUTE: u64 = 60_000;
const HOUR: u64 = 60 * MINUTE;

/// Grenzen pro Empfänger und Art (Songs und Playlists zählen zusammen)
pub fn limits(kind: &str) -> &'static [Limit] {
    match group(kind) {
        "invite" => &[Limit { max: 1, window: 2 * MINUTE }, Limit { max: 5, window: HOUR }],
        "share" => &[Limit { max: 3, window: MINUTE }, Limit { max: 15, window: HOUR }],
        _ => &[],
    }
}

/// Grenze über alle Empfänger zusammen (gegen Rundschreiben an alle Freunde)
const TOTAL: Limit = Limit { max: 40, window: HOUR };

fn group(kind: &str) -> &'static str {
    match kind {
        // Einladungen zu gemeinsamen Playlists zählen wie geschickte Playlists
        "song" | "playlist" | "shared" => "share",
        "invite" => "invite",
        _ => "",
    }
}

/// Wie lange noch warten, bis eine weitere Nachricht erlaubt ist (0 = jetzt erlaubt).
/// `times`: Zeitpunkte der bisherigen Nachrichten (beliebige Reihenfolge).
fn wait_for(times: &[u64], limits: &[Limit], now: u64) -> u64 {
    let mut wait = 0;
    for limit in limits {
        let mut recent: Vec<u64> = times.iter().copied().filter(|&t| t <= now && now - t < limit.window).collect();
        if recent.len() >= limit.max {
            recent.sort_unstable();
            // Erst wenn die älteste der letzten `max` Nachrichten aus dem Fenster fällt
            let oldest = recent[recent.len() - limit.max];
            wait = wait.max(oldest + limit.window - now);
        }
    }
    wait
}

/// „40 s“, „3 min“
pub fn wait_text(ms: u64) -> String {
    let s = ms.div_ceil(1000).max(1);
    if s < 60 {
        format!("{s} s")
    } else {
        format!("{} min", s.div_ceil(60))
    }
}

/// Gesendete Nachrichten dieser Sitzung (zum Prüfen vor dem Senden)
#[derive(Default)]
pub struct Limiter {
    /// (Empfänger, Gruppe, Zeit)
    sent: Vec<(String, &'static str, u64)>,
}

impl Limiter {
    /// Darf jetzt eine Nachricht dieser Art an `to`? Sonst: Wartezeit in ms.
    pub fn check(&self, to: &str, kind: &str, now: u64) -> Result<(), u64> {
        let g = group(kind);
        if g.is_empty() {
            return Ok(());
        }
        let same: Vec<u64> = self.sent.iter().filter(|(t, k, _)| t == to && *k == g).map(|(_, _, at)| *at).collect();
        let all: Vec<u64> = self.sent.iter().map(|(_, _, at)| *at).collect();
        let wait = wait_for(&same, limits(kind), now).max(wait_for(&all, &[TOTAL], now));
        if wait == 0 { Ok(()) } else { Err(wait) }
    }

    pub fn record(&mut self, to: &str, kind: &str, now: u64) {
        let g = group(kind);
        if g.is_empty() {
            return;
        }
        self.sent.push((to.to_string(), g, now));
        // Alles älter als das längste Fenster vergessen
        self.sent.retain(|(_, _, at)| now.saturating_sub(*at) < HOUR);
    }
}

/// Eingang filtern: pro Absender und Art nur so viele Nachrichten, wie die Grenzen erlauben
/// (die ältesten zählen, der Rest ist Spam). Gibt die IDs zurück, die verworfen werden.
/// `messages`: (id, Absender, Art, Zeit)
pub fn filter_incoming(messages: &[(String, String, String, u64)]) -> Vec<String> {
    let mut sorted: Vec<&(String, String, String, u64)> = messages.iter().collect();
    sorted.sort_by_key(|m| m.3);
    let mut accepted: HashMap<(&str, &str), Vec<u64>> = HashMap::new();
    let mut spam = Vec::new();
    for (id, from, kind, at) in sorted {
        let g = group(kind);
        if g.is_empty() {
            continue;
        }
        let times = accepted.entry((from.as_str(), g)).or_default();
        if wait_for(times, limits(kind), *at) > 0 {
            spam.push(id.clone());
        } else {
            times.push(*at);
        }
    }
    spam
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn songs_per_minute() {
        let mut l = Limiter::default();
        for i in 0..3 {
            assert!(l.check("a", "song", 1000 + i).is_ok());
            l.record("a", "song", 1000 + i);
        }
        // Vierter Song in derselben Minute: warten, bis der erste aus dem Fenster fällt
        assert_eq!(l.check("a", "song", 2000), Err(MINUTE - 1000));
        // Playlists zählen mit, andere Personen nicht
        assert!(l.check("a", "playlist", 2000).is_err());
        assert!(l.check("b", "song", 2000).is_ok());
        assert!(l.check("a", "song", 1000 + MINUTE).is_ok());
    }

    #[test]
    fn invites() {
        let mut l = Limiter::default();
        l.record("a", "invite", 0);
        assert!(l.check("a", "invite", MINUTE).is_err());
        assert!(l.check("a", "song", MINUTE).is_ok());
        assert!(l.check("a", "invite", 2 * MINUTE).is_ok());
    }

    #[test]
    fn hourly_limit() {
        let mut l = Limiter::default();
        // 15 Songs, schön verteilt (alle 2 Minuten)
        for i in 0..15 {
            let t = i * 2 * MINUTE;
            assert!(l.check("a", "song", t).is_ok(), "Song {i}");
            l.record("a", "song", t);
        }
        assert!(l.check("a", "song", 30 * MINUTE).is_err());
        assert!(l.check("a", "song", HOUR).is_ok());
    }

    #[test]
    fn total_limit() {
        let mut l = Limiter::default();
        for i in 0..40u64 {
            l.record(&format!("f{i}"), "song", i * 1000);
        }
        assert!(l.check("neu", "song", 50_000).is_err());
    }

    #[test]
    fn incoming() {
        let m = |id: &str, from: &str, kind: &str, at: u64| (id.to_string(), from.to_string(), kind.to_string(), at);
        let msgs = vec![
            m("1", "x", "song", 0),
            m("2", "x", "song", 1000),
            m("3", "x", "song", 2000),
            m("4", "x", "song", 3000),
            m("5", "y", "song", 3000),
            m("6", "x", "invite", 0),
            m("7", "x", "invite", 10_000),
            m("8", "x", "request", 0),
            m("9", "x", "song", MINUTE + 500),
        ];
        let mut spam = filter_incoming(&msgs);
        spam.sort();
        assert_eq!(spam, vec!["4", "7"]);
    }

    #[test]
    fn texts() {
        assert_eq!(wait_text(1), "1 s");
        assert_eq!(wait_text(40_000), "40 s");
        assert_eq!(wait_text(61_000), "2 min");
    }
}
