//! Wochen-Challenges (Ticket „Bonuspunkte durch Wochen-Challenges“, baut auf points.rs auf).
//!
//! Jede Woche (Montag bis Sonntag, Ortszeit) gibt es `PER_WEEK` Challenges aus den festen
//! Vorlagen in `TEMPLATES`. Die Auswahl hängt nur an der Woche – alle bekommen dieselben, so
//! können Freunde sich vergleichen. Wer kein Konto hat (oder die Freunde abgeschaltet hat),
//! bekommt statt der Freundes-Challenges andere aus der Liste. Die Auswahl wird beim ersten
//! Mal in der Woche gemerkt (`challenges.json`) und ändert sich danach nicht mehr.
//!
//! Neue Challenge: Eintrag in `TEMPLATES`. Zählt sie etwas Neues, eine neue `Kind` und an der
//! passenden Stelle `App::challenge_event(Kind::…, schlüssel)` aufrufen.
//!
//! Nicht ausnutzbar:
//! - Gezählt werden nur echte Ereignisse: Songs, die so lange gehört wurden wie für Punkte
//!   (`points::threshold`, Aufruf aus `App::points_heard`), bzw. erfolgreich verschickte Songs.
//! - Jedes Ereignis zählt je Challenge nur einmal (Schlüssel, z. B. derselbe Song).
//! - „Neue Songs“ zählt die Buchungen `new_song` – mit deren Tageslimit.
//! - Die Bonusbuchung hat die ID `ch_<vorlage>_<woche>`: pro Woche nur einmal, auch über
//!   mehrere Geräte (gleiche ID, siehe `Ledger::merge`).
//!
//! Bonuspunkte sind normale Buchungen (Grund `challenge_<vorlage>`) und zählen darum in
//! Woche/Monat/gesamt und in der Rangliste mit. Höchstens `MAX_BONUS_WEEK` pro Woche – so
//! viel Luft haben die Firestore-Regeln für `scores/{uid}`.

use std::collections::HashMap;

use serde::{Deserialize, Serialize};

use crate::{
    account::fnv_hash,
    points::{week_start, Ledger, NEW_SONG},
};

/// Was eine Challenge zählt
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// Neu entdeckte Songs (Buchungen `new_song` dieser Woche)
    NewSongs,
    /// Songs von Künstlern, die vor dieser Woche höchstens `RARE_MAX_PLAYS`-mal gehört wurden
    RareArtists,
    /// Songs, gehört im „Zusammen hören“-Raum mit mindestens einer weiteren Person
    Together,
    /// An Freunde geschickte Songs oder Playlists
    Share,
    /// Tage mit mindestens einem gehörten Song
    Days,
}

impl Kind {
    pub fn key(self) -> &'static str {
        match self {
            Kind::NewSongs => "new_songs",
            Kind::RareArtists => "rare_artists",
            Kind::Together => "together",
            Kind::Share => "share",
            Kind::Days => "days",
        }
    }
}

/// Vorlage einer Challenge
#[derive(Debug)]
pub struct Template {
    /// Fest (steckt in der Buchungs-ID, nie ändern)
    pub id: &'static str,
    pub title: &'static str,
    pub kind: Kind,
    pub target: usize,
    pub bonus: i64,
    /// Geht nur mit Konto und Freunden
    pub social: bool,
}

pub const TEMPLATES: &[Template] = &[
    Template { id: "discover", title: "Entdecke 20 neue Songs", kind: Kind::NewSongs, target: 20, bonus: 50, social: false },
    Template { id: "rare_artists", title: "Hör 5 Songs von Künstlern, die du sonst kaum hörst", kind: Kind::RareArtists, target: 5, bonus: 50, social: false },
    Template { id: "days", title: "Hör an 5 verschiedenen Tagen Musik", kind: Kind::Days, target: 5, bonus: 30, social: false },
    Template { id: "together", title: "Hör 3 Songs mit einem Freund zusammen", kind: Kind::Together, target: 3, bonus: 40, social: true },
    Template { id: "share", title: "Schick einem Freund einen Song", kind: Kind::Share, target: 1, bonus: 20, social: true },
];

/// So viele Challenges pro Woche
pub const PER_WEEK: usize = 3;
/// Höchstens eine Freundes-Challenge pro Woche (der Rest geht auch allein)
const MAX_SOCIAL: usize = 1;
/// Höchstens so viele Bonuspunkte pro Woche (Luft in den Firestore-Regeln, siehe Test)
pub const MAX_BONUS_WEEK: i64 = 500;
/// Grund der Bonusbuchung: `challenge_<vorlage>`
pub const REASON_PREFIX: &str = "challenge_";
/// „Kaum gehört“: vor dieser Woche höchstens so viele Wiedergaben des Künstlers
pub const RARE_MAX_PLAYS: usize = 2;
/// Höchstens so viele Schlüssel je Art merken (Datei bleibt klein)
const MAX_KEYS: usize = 200;

pub fn template(id: &str) -> Option<&'static Template> {
    TEMPLATES.iter().find(|t| t.id == id)
}

/// Challenges der Woche: für alle gleich (nur die Woche entscheidet), ohne Freunde nur die
/// Vorlagen, die allein gehen
pub fn choose(week_key: i64, friends: bool) -> Vec<&'static Template> {
    let mut list: Vec<&Template> = TEMPLATES.iter().filter(|t| friends || !t.social).collect();
    list.sort_by_key(|t| fnv_hash(&format!("{week_key}|{}", t.id)));
    let mut out = Vec::new();
    let mut social = 0;
    for t in list {
        if out.len() == PER_WEEK {
            break;
        }
        if t.social {
            if social == MAX_SOCIAL {
                continue;
            }
            social += 1;
        }
        out.push(t);
    }
    out
}

/// ID der Bonusbuchung (gleich auf allen Geräten → nur einmal pro Woche)
pub fn bonus_id(t: &Template, week_key: i64) -> String {
    format!("ch_{}_{week_key}", t.id)
}

/// Stand der laufenden Woche (`challenges.json`, nur auf diesem Gerät)
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Week {
    /// Montag der Woche (Tage seit 1970), siehe `points::week_start`
    pub week_key: i64,
    /// Vorlagen-IDs
    pub chosen: Vec<String>,
    /// Art → gezählte Schlüssel (z. B. Song-IDs, Tage)
    pub progress: HashMap<String, Vec<String>>,
}

/// Fortschritt einer Challenge
#[derive(Clone, Debug)]
pub struct Status {
    pub template: &'static Template,
    pub count: usize,
    pub done: bool,
}

impl Week {
    /// Auf die Woche von `now` bringen (neue Woche: neu auswählen). `true`, wenn sich etwas geändert hat.
    pub fn ensure(&mut self, now: u64, offset: i64, friends: bool) -> bool {
        let (_, key) = week_start(now, offset);
        if self.week_key == key && !self.chosen.is_empty() {
            return false;
        }
        *self = Week { week_key: key, chosen: choose(key, friends).iter().map(|t| t.id.to_string()).collect(), progress: HashMap::new() };
        true
    }

    pub fn templates(&self) -> Vec<&'static Template> {
        self.chosen.iter().filter_map(|id| template(id)).collect()
    }

    /// Ereignis zählen (nur wenn eine Challenge dieser Woche es braucht, jeder Schlüssel einmal).
    /// `true`, wenn es neu war.
    pub fn record(&mut self, kind: Kind, key: &str) -> bool {
        if key.is_empty() || !self.templates().iter().any(|t| t.kind == kind) {
            return false;
        }
        let keys = self.progress.entry(kind.key().to_string()).or_default();
        if keys.len() >= MAX_KEYS || keys.iter().any(|k| k == key) {
            return false;
        }
        keys.push(key.to_string());
        true
    }

    fn count(&self, t: &Template, ledger: &Ledger, since: u64) -> usize {
        match t.kind {
            Kind::NewSongs => ledger.count(NEW_SONG, since, u64::MAX),
            kind => self.progress.get(kind.key()).map_or(0, Vec::len),
        }
    }

    /// Fortschritt aller Challenges dieser Woche
    pub fn status(&self, ledger: &Ledger, now: u64, offset: i64) -> Vec<Status> {
        let (since, _) = week_start(now, offset);
        self.templates()
            .into_iter()
            .map(|t| {
                let done = ledger.has(&bonus_id(t, self.week_key));
                let count = if done { t.target } else { self.count(t, ledger, since).min(t.target) };
                Status { template: t, count, done }
            })
            .collect()
    }

    /// Geschaffte Challenges gutschreiben (je Woche nur einmal). Liefert die neu geschafften.
    pub fn complete(&self, ledger: &mut Ledger, now: u64, offset: i64, device: &str) -> Vec<&'static Template> {
        let (since, key) = week_start(now, offset);
        if key != self.week_key {
            return Vec::new();
        }
        let mut done = Vec::new();
        for t in self.templates() {
            if self.count(t, ledger, since) < t.target {
                continue;
            }
            let id = bonus_id(t, key);
            if ledger.award(id, &format!("{REASON_PREFIX}{}", t.id), t.bonus, now, format!("week:{key}")).is_some() {
                if let Some(e) = ledger.entries.last_mut() {
                    e.title = t.title.to_string();
                    e.dev = device.to_string();
                }
                done.push(t);
            }
        }
        done
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::points::{DAY, NEW_SONG_POINTS};

    // Mittwoch, 9.12.2026 12:00 UTC
    const NOW: u64 = 1_796_817_600_000;

    fn week_with(ids: &[&str]) -> Week {
        let (_, key) = week_start(NOW, 0);
        Week { week_key: key, chosen: ids.iter().map(|s| s.to_string()).collect(), progress: HashMap::new() }
    }

    #[test]
    fn templates_are_sound() {
        let mut ids: Vec<&str> = TEMPLATES.iter().map(|t| t.id).collect();
        ids.sort();
        ids.dedup();
        assert_eq!(ids.len(), TEMPLATES.len(), "IDs eindeutig");
        assert!(TEMPLATES.iter().all(|t| t.target > 0 && t.bonus > 0));
        assert!(TEMPLATES.iter().filter(|t| !t.social).count() >= PER_WEEK, "auch ohne Freunde genug Challenges");
        // Was auch immer ausgewählt wird: passt in die Luft der Firestore-Regeln
        let mut bonuses: Vec<i64> = TEMPLATES.iter().map(|t| t.bonus).collect();
        bonuses.sort_by(|a, b| b.cmp(a));
        assert!(bonuses.iter().take(PER_WEEK).sum::<i64>() <= MAX_BONUS_WEEK);
    }

    #[test]
    fn choice_is_stable_and_same_for_everyone() {
        for week in 20_000..20_060 {
            let a = choose(week, true);
            assert_eq!(a.len(), PER_WEEK);
            assert_eq!(a.iter().map(|t| t.id).collect::<Vec<_>>(), choose(week, true).iter().map(|t| t.id).collect::<Vec<_>>());
            assert!(a.iter().filter(|t| t.social).count() <= MAX_SOCIAL);
            let alone = choose(week, false);
            assert_eq!(alone.len(), PER_WEEK);
            assert!(alone.iter().all(|t| !t.social), "ohne Freunde keine Freundes-Challenge");
        }
        // Es wechselt von Woche zu Woche
        let all: std::collections::HashSet<Vec<&str>> = (20_000..20_020).map(|w| choose(w, true).iter().map(|t| t.id).collect()).collect();
        assert!(all.len() > 1);
    }

    #[test]
    fn new_week_starts_fresh_and_keeps_the_choice() {
        let mut w = Week::default();
        assert!(w.ensure(NOW, 0, false));
        let chosen = w.chosen.clone();
        assert!(!w.ensure(NOW + DAY as u64, 0, true), "Auswahl bleibt die Woche über");
        assert_eq!(w.chosen, chosen);
        w.progress.insert("days".into(), vec!["1".into()]);
        assert!(w.ensure(NOW + 7 * DAY as u64, 0, false));
        assert!(w.progress.is_empty());
        assert_eq!(w.week_key, week_start(NOW, 0).1 + 7);
    }

    #[test]
    fn events_count_once_and_only_when_needed() {
        let mut w = week_with(&["days", "rare_artists"]);
        assert!(w.record(Kind::Days, "20431"));
        assert!(!w.record(Kind::Days, "20431"), "derselbe Tag zählt einmal");
        assert!(!w.record(Kind::Share, "lea|x"), "keine Challenge dafür diese Woche");
        assert!(!w.record(Kind::RareArtists, ""));
        assert!(w.progress.get("share").is_none());
    }

    #[test]
    fn bonus_once_per_week() {
        let mut w = week_with(&["days", "share", "discover"]);
        let mut l = Ledger::default();
        for day in 0..4 {
            w.record(Kind::Days, &day.to_string());
        }
        assert!(w.complete(&mut l, NOW, 0, "pc").is_empty(), "4 von 5 Tagen");
        w.record(Kind::Days, "4");
        w.record(Kind::Share, "lea|song");
        let done: Vec<&str> = w.complete(&mut l, NOW, 0, "pc").iter().map(|t| t.id).collect();
        assert_eq!(done, ["days", "share"]);
        assert_eq!(l.balance(), 30 + 20);
        assert_eq!(l.entries[0].reason, "challenge_days");
        assert_eq!(l.entries[0].title, "Hör an 5 verschiedenen Tagen Musik");
        // Nochmal: nichts mehr
        w.record(Kind::Share, "max|song");
        assert!(w.complete(&mut l, NOW + 1000, 0, "pc").is_empty());
        assert_eq!(l.balance(), 50);
        // Zweites Gerät mit eigenem Fortschritt: gleiche Buchungs-ID, nach dem Abgleich nur einmal
        let mut laptop = Ledger::default();
        let mut w2 = week_with(&["share"]);
        w2.record(Kind::Share, "tom|x");
        assert_eq!(w2.complete(&mut laptop, NOW + 5000, 0, "laptop").len(), 1);
        assert!(!l.merge(laptop.entries.clone()), "frühere Buchung bleibt");
        assert_eq!(l.balance(), 50);
        // Status zeigt geschafft
        let s = w.status(&l, NOW, 0);
        assert!(s.iter().find(|s| s.template.id == "share").unwrap().done);
        assert!(!s.iter().find(|s| s.template.id == "discover").unwrap().done);
    }

    #[test]
    fn new_songs_come_from_the_ledger() {
        let w = week_with(&["discover"]);
        let mut l = Ledger::default();
        let (since, _) = week_start(NOW, 0);
        // Songs aus der Vorwoche zählen nicht
        for i in 0..5 {
            l.award(format!("old{i}"), NEW_SONG, NEW_SONG_POINTS, since - 1000, String::new());
        }
        for i in 0..19 {
            l.award(format!("ns{i}"), NEW_SONG, NEW_SONG_POINTS, since + i, String::new());
        }
        assert_eq!(w.status(&l, NOW, 0)[0].count, 19);
        assert!(w.complete(&mut l, NOW, 0, "pc").is_empty());
        l.award("ns19".into(), NEW_SONG, NEW_SONG_POINTS, NOW, String::new());
        assert_eq!(w.complete(&mut l, NOW, 0, "pc").len(), 1);
        let s = l.summary(NOW, 0);
        assert_eq!(s.week, 20 * NEW_SONG_POINTS + 50, "Bonus zählt in der Woche");
        assert_eq!(s.songs_week, 20, "Bonus ist kein Song");
    }

    #[test]
    fn last_weeks_progress_brings_nothing_next_week() {
        let mut w = week_with(&["share"]);
        w.record(Kind::Share, "lea|x");
        let mut l = Ledger::default();
        assert!(w.complete(&mut l, NOW + 7 * DAY as u64, 0, "pc").is_empty());
    }
}
