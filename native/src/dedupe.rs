//! Doppelte Songs erkennen: derselbe Song aus verschiedenen Quellen (YouTube, Spotify, SoundCloud,
//! lokal) über bereinigten Titel, Künstler und Länge. Zusätze wie „(Official Video)“ oder „feat. …“
//! zählen nicht; „(Live)“, „(Remix)“ oder „(Acoustic)“ bleiben, weil das andere Fassungen sind.

use crate::player::Track;

/// So weit dürfen die Längen auseinanderliegen (Sekunden), z. B. Stille oder Intro im Video
pub const DURATION_TOLERANCE: f64 = 5.0;

/// Zusätze in Klammern, die nichts an der Aufnahme ändern
const NOISE: &[&str] = &[
    "official", "offizielles", "video", "audio", "lyric", "lyrics", "visualizer", "visualiser", "hd", "hq", "4k", "mv",
    "m/v", "explicit", "clean", "feat", "feat.", "ft", "ft.", "featuring", "with", "prod", "prod.", "remaster", "remastered",
    "color coded", "topic",
];

/// Vergleichbare Form eines Songs
#[derive(Clone, Debug, PartialEq)]
pub struct SongKey {
    pub title: String,
    /// Bereinigte Künstlernamen (mindestens der Hauptkünstler)
    pub artists: Vec<String>,
    /// Sekunden, 0 = unbekannt
    pub duration: f64,
}

impl SongKey {
    pub fn of(track: &Track) -> Self {
        let mut names: Vec<String> = track.artists.iter().map(|a| a.name.clone()).collect();
        if names.is_empty() {
            names.extend(track.artist.clone());
        }
        let mut artists: Vec<String> = Vec::new();
        for name in &names {
            for part in split_artists(name) {
                let a = normalize_artist(&part);
                if !a.is_empty() && !artists.contains(&a) {
                    artists.push(a);
                }
            }
        }
        // Gäste im Titel („Song (feat. X)“) zählen auch als Künstler
        for guest in title_guests(&track.title) {
            let a = normalize_artist(&guest);
            if !a.is_empty() && !artists.contains(&a) {
                artists.push(a);
            }
        }
        Self { title: normalize_title(&track.title, &artists), artists, duration: track.duration }
    }

    /// Erster (Haupt-)Künstler, z. B. für den Abstand bei Smart Shuffle
    pub fn main_artist(&self) -> Option<&str> {
        self.artists.first().map(String::as_str)
    }

    pub fn matches(&self, other: &SongKey) -> bool {
        if self.title.is_empty() || self.title != other.title {
            return false;
        }
        // Beide Künstler bekannt → mindestens einer muss übereinstimmen
        if !self.artists.is_empty() && !other.artists.is_empty() && !self.artists.iter().any(|a| other.artists.contains(a)) {
            return false;
        }
        // Länge nur vergleichen, wenn beide sie kennen
        if self.duration > 0.0 && other.duration > 0.0 && (self.duration - other.duration).abs() > DURATION_TOLERANCE {
            return false;
        }
        true
    }
}

/// Derselbe Eintrag (gleiche Quelle und ID)
pub fn same_entry(a: &Track, b: &Track) -> bool {
    a.source == b.source && a.id == b.id
}

/// Derselbe Song (gleicher Eintrag oder erkannt über Titel, Künstler und Länge)
#[cfg_attr(not(test), allow(dead_code))]
pub fn same_song(a: &Track, b: &Track) -> bool {
    same_entry(a, b) || SongKey::of(a).matches(&SongKey::of(b))
}

/// Erster Song aus `list`, der derselbe Song wie `track` ist, aber ein anderer Eintrag
pub fn find_other<'a>(track: &Track, list: impl IntoIterator<Item = &'a Track>) -> Option<&'a Track> {
    let key = SongKey::of(track);
    list.into_iter().find(|t| !same_entry(t, track) && key.matches(&SongKey::of(t)))
}

/// Doppelte zusammenfassen: nur das erste Vorkommen jedes Songs bleibt.
/// Gibt die Positionen der bleibenden Songs zurück.
pub fn merged_indices(list: &[Track]) -> Vec<usize> {
    let mut kept: Vec<(usize, SongKey)> = Vec::new();
    for (i, track) in list.iter().enumerate() {
        let key = SongKey::of(track);
        if !kept.iter().any(|(j, k)| same_entry(&list[*j], track) || k.matches(&key)) {
            kept.push((i, key));
        }
    }
    kept.into_iter().map(|(i, _)| i).collect()
}

/// Quelle für Hinweise („als YouTube-Song“)
pub fn source_label(source: &str) -> &'static str {
    match source {
        "youtube" => "YouTube",
        "spotify" => "Spotify",
        "soundcloud" => "SoundCloud",
        "local" => "lokale Datei",
        _ => "andere Quelle",
    }
}

/// Kleinbuchstaben, Umlaute und Akzente vereinfacht, Satzzeichen weg, Leerzeichen zusammengefasst
fn simplify(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars().flat_map(char::to_lowercase) {
        let mapped: &str = match c {
            'ä' | 'á' | 'à' | 'â' | 'ã' | 'å' => "a",
            'ö' | 'ó' | 'ò' | 'ô' | 'õ' | 'ø' => "o",
            'ü' | 'ú' | 'ù' | 'û' => "u",
            'é' | 'è' | 'ê' | 'ë' => "e",
            'í' | 'ì' | 'î' | 'ï' => "i",
            'ñ' => "n",
            'ç' => "c",
            'ß' => "ss",
            '&' => " and ",
            '$' => "s",
            c if c.is_alphanumeric() => {
                out.push(c);
                continue;
            }
            // Apostrophe verbinden („don't“ = „dont“)
            '\'' | '’' | '`' | '´' => "",
            _ => " ",
        };
        out.push_str(mapped);
    }
    out.split_whitespace().collect::<Vec<_>>().join(" ")
}

/// Mehrere Künstler in einem Namen („A, B & C“, „A feat. B“, „A x B“)
fn split_artists(name: &str) -> Vec<String> {
    let lower = format!(" {} ", name.to_lowercase());
    let mut text = lower;
    for sep in [" feat. ", " feat ", " ft. ", " ft ", " featuring ", " & ", " x ", " und ", " and ", " with ", " vs. ", " vs "] {
        text = text.replace(sep, ",");
    }
    text.split([',', ';', '/', '+']).map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect()
}

/// „Künstler - Topic“, „KünstlerVEVO“ und „Official“ weg
fn normalize_artist(name: &str) -> String {
    let mut a = simplify(name);
    for suffix in [" topic", " official", " vevo", "vevo"] {
        if let Some(rest) = a.strip_suffix(suffix) {
            if !rest.trim().is_empty() {
                a = rest.trim().to_string();
            }
        }
    }
    a.strip_prefix("the ").map(str::to_string).unwrap_or(a)
}

/// Gäste aus „(feat. X)“, „[ft. X]“ oder „feat. X“ am Ende des Titels
fn title_guests(title: &str) -> Vec<String> {
    let lower = title.to_lowercase();
    for marker in ["feat. ", "feat ", "ft. ", "featuring "] {
        let Some(pos) = lower.find(marker) else { continue };
        // Nur als eigenes Wort
        if pos > 0 && lower[..pos].chars().last().is_some_and(char::is_alphanumeric) {
            continue;
        }
        let rest = &title[pos + marker.len()..];
        let end = rest.find([')', ']', '-', '|']).unwrap_or(rest.len());
        return split_artists(&rest[..end]);
    }
    Vec::new()
}

/// Titel ohne Zusätze, Gäste und vorangestellten Künstler („Künstler - Titel“ bei YouTube)
pub fn normalize_title(title: &str, artists: &[String]) -> String {
    let mut t = title.to_string();
    // Klammern mit Zusätzen entfernen (mehrfach, auch verschachtelt)
    loop {
        let Some((start, end)) = find_bracket(&t) else { break };
        let inner = simplify(&t[start + 1..end]);
        let noise = is_noise(&inner, true);
        let replacement = if noise { " " } else { "\u{1}" };
        // Behaltene Klammern markieren, damit die Schleife weiterkommt
        let kept = format!("{replacement}{}{replacement}", if noise { String::new() } else { inner });
        t.replace_range(start..=end, &kept);
    }
    let mut t = t.replace('\u{1}', " ");
    // „feat. X“ ohne Klammern am Ende
    let lower = t.to_lowercase();
    for marker in [" feat. ", " feat ", " ft. ", " featuring "] {
        if let Some(pos) = lower.find(marker) {
            t.truncate(pos);
            break;
        }
    }
    // Zusätze nach „ - “ oder „ | “ wie „- Official Video“, „| Lyrics“
    let mut parts: Vec<String> = t.split([' ', '\u{a0}']).collect::<Vec<_>>().join(" ").split(" - ").map(str::to_string).collect();
    if parts.len() == 1 {
        parts = t.split(" | ").map(str::to_string).collect();
    }
    parts.retain(|p| {
        let s = simplify(p);
        !is_noise(&s, false)
    });
    // „Künstler - Titel“: vorne stehenden Künstler weglassen
    if parts.len() >= 2 {
        let first = normalize_artist(&parts[0]);
        let first_artists: Vec<String> = split_artists(&parts[0]).iter().map(|a| normalize_artist(a)).collect();
        if artists.contains(&first) || first_artists.iter().any(|a| artists.contains(a)) {
            parts.remove(0);
        }
    }
    simplify(&parts.join(" "))
}

/// Zusatz ohne Bedeutung für die Aufnahme? `bracket`: stand in Klammern (dort zählt auch
/// „feat. …“ oder „with …“ am Anfang)
fn is_noise(simplified: &str, bracket: bool) -> bool {
    let s = simplified;
    let first = s.split(' ').next().unwrap_or("");
    s.is_empty()
        || NOISE.contains(&s)
        || (bracket && NOISE.contains(&first))
        || s.contains("official")
        || s.contains("remaster")
        || s.ends_with(" video")
        || s.ends_with(" audio")
        || s.ends_with(" lyrics")
}

/// Erste innerste Klammer (rund oder eckig): Positionen von Auf und Zu
fn find_bracket(text: &str) -> Option<(usize, usize)> {
    let mut open: Option<usize> = None;
    for (i, c) in text.char_indices() {
        match c {
            '(' | '[' => open = Some(i),
            ')' | ']' => {
                if let Some(start) = open {
                    return Some((start, i));
                }
            }
            _ => {}
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::player::ArtistRef;

    fn track(source: &str, id: &str, title: &str, artist: &str, duration: f64) -> Track {
        Track {
            source: source.into(),
            id: id.into(),
            title: title.into(),
            artist: Some(artist.into()),
            artists: vec![ArtistRef { id: None, name: artist.into() }],
            duration,
            ..Default::default()
        }
    }

    #[test]
    fn same_song_from_different_sources() {
        let yt = track("youtube", "abc", "Blinding Lights (Official Video)", "The Weeknd", 202.0);
        let sp = track("spotify", "123", "Blinding Lights", "The Weeknd", 200.0);
        let sc = track("soundcloud", "9", "The Weeknd - Blinding Lights [Lyrics]", "theweeknd", 203.0);
        let local = track("local", "C:/x.mp3", "blinding lights", "The Weeknd", 0.0);
        assert!(same_song(&yt, &sp));
        assert!(same_song(&yt, &local));
        assert!(same_song(&sp, &local));
        // SoundCloud-Kanalname weicht ab, aber Titel enthält den Künstler
        let sc2 = track("soundcloud", "9", "The Weeknd - Blinding Lights [Lyrics]", "The Weeknd", 203.0);
        assert!(same_song(&sc2, &sp));
        assert!(!same_song(&sc, &track("youtube", "x", "Blinding Lights", "Someone Else", 202.0)));
    }

    #[test]
    fn feat_and_extras_are_ignored() {
        let a = track("youtube", "a", "Stay (feat. Justin Bieber)", "The Kid LAROI", 141.0);
        let b = track("spotify", "b", "STAY", "The Kid LAROI, Justin Bieber", 138.0);
        assert!(same_song(&a, &b));
        let c = track("youtube", "c", "Stay ft. Justin Bieber - Official Music Video", "The Kid LAROI", 143.0);
        assert!(same_song(&a, &c));
        let d = track("youtube", "d", "Stay [Official Audio] (HD)", "The Kid LAROI", 141.0);
        assert!(same_song(&b, &d));
    }

    #[test]
    fn topic_and_vevo_channels() {
        let a = track("youtube", "a", "Hello", "Adele - Topic", 295.0);
        let b = track("youtube", "b", "Adele - Hello (Official Music Video)", "AdeleVEVO", 367.0);
        // Musikvideo ist deutlich länger → anderer Eintrag
        assert!(!same_song(&a, &b));
        let c = track("spotify", "c", "Hello", "Adele", 295.5);
        assert!(same_song(&a, &c));
    }

    #[test]
    fn duration_tolerance() {
        let a = track("youtube", "a", "Song", "Band", 200.0);
        assert!(same_song(&a, &track("spotify", "b", "Song", "Band", 204.0)));
        assert!(same_song(&a, &track("spotify", "b", "Song", "Band", 195.0)));
        assert!(!same_song(&a, &track("spotify", "b", "Song", "Band", 210.0)));
        // Unbekannte Länge zählt nicht dagegen
        assert!(same_song(&a, &track("local", "b", "Song", "Band", 0.0)));
    }

    #[test]
    fn different_versions_stay_apart() {
        let a = track("youtube", "a", "Song", "Band", 200.0);
        assert!(!same_song(&a, &track("spotify", "b", "Song (Live)", "Band", 201.0)));
        assert!(!same_song(&a, &track("spotify", "b", "Song (Acoustic)", "Band", 201.0)));
        assert!(!same_song(&a, &track("spotify", "b", "Song - Remix", "Band", 201.0)));
        assert!(!same_song(&a, &track("spotify", "b", "Another Song", "Band", 200.0)));
    }

    #[test]
    fn accents_and_punctuation() {
        let a = track("spotify", "a", "Über den Wolken", "Reinhard Mey", 230.0);
        let b = track("youtube", "b", "Uber den Wolken!", "Reinhard Mey", 231.0);
        assert!(same_song(&a, &b));
        let c = track("youtube", "c", "Don’t Stop Me Now", "Queen", 210.0);
        let d = track("spotify", "d", "Don't Stop Me Now - Remastered 2011", "Queen", 209.0);
        assert!(same_song(&c, &d));
    }

    #[test]
    fn find_other_skips_same_entry() {
        let a = track("youtube", "a", "Song", "Band", 200.0);
        let list = vec![a.clone(), track("spotify", "b", "Song (Official Video)", "Band", 201.0)];
        assert_eq!(find_other(&a, &list).map(|t| t.id.as_str()), Some("b"));
        assert!(find_other(&a, &list[..1]).is_none());
    }

    #[test]
    fn merging_keeps_first() {
        let list = vec![
            track("youtube", "a", "Song", "Band", 200.0),
            track("spotify", "b", "Other", "Band", 180.0),
            track("spotify", "c", "Song", "Band", 201.0),
            track("local", "d", "Other (Official Audio)", "Band", 0.0),
            track("youtube", "e", "Third", "Band", 100.0),
        ];
        assert_eq!(merged_indices(&list), vec![0, 1, 4]);
    }
}
