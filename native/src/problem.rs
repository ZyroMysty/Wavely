//! Fehler verständlich machen: Aus der technischen Meldung (HTTP-Status, yt-dlp-Ausgabe, …) wird
//! die Ursache erkannt und ein einfacher Satz mit Hinweis, was man tun kann. Die technische
//! Meldung landet nur im automatischen Fehlerbericht (siehe errorlog), nie in der Oberfläche.

use std::time::Duration;

/// Typische Ursachen
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cause {
    /// Keine Internetverbindung
    Offline,
    /// YouTube verweigert gerade (403, zu viele Anfragen, „kein Bot“-Prüfung)
    Refused,
    /// Song gibt es nicht (mehr) oder er ist im Land gesperrt
    Unavailable,
    /// Ab 18 – nur mit Anmeldung
    AgeRestricted,
    /// Ab 18 – angemeldet, aber im Google-Konto fehlt der Altersnachweis
    AgeUnverified,
    /// Anmeldung abgelaufen
    LoginExpired,
    /// Dienst nicht erreichbar (Serverfehler, Zeitüberschreitung bei bestehendem Internet)
    ServiceDown,
    /// Sonstiges
    Other,
}

impl Cause {
    /// Lohnt es sich, gleich still noch einmal zu versuchen?
    pub fn temporary(self) -> bool {
        matches!(self, Cause::Offline | Cause::Refused | Cause::ServiceDown)
    }

    /// Hilft „Erneut versuchen“ überhaupt?
    pub fn retryable(self) -> bool {
        !matches!(self, Cause::Unavailable | Cause::AgeRestricted | Cause::AgeUnverified)
    }

    /// Kurzer Satz: was ist los und was kann man tun (ohne Technik).
    /// `service`: betroffener Dienst („YouTube“, „Spotify“, …), leer wenn unbekannt
    pub fn hint(self, service: &str) -> String {
        match self {
            Cause::Offline => "Keine Internetverbindung – prüfe WLAN oder Netzwerkkabel.".into(),
            Cause::Refused if service.is_empty() => "Der Zugriff wird gerade verweigert – in ein paar Minuten nochmal versuchen.".into(),
            Cause::Refused => format!("{service} blockt gerade – in ein paar Minuten nochmal versuchen."),
            Cause::Unavailable => "Nicht verfügbar – gelöscht, privat oder in deinem Land gesperrt.".into(),
            Cause::AgeRestricted => "Ab 18 – dafür unter Einstellungen → Dienste bei YouTube Music anmelden.".into(),
            Cause::AgeUnverified => "Ab 18 – bestätige dafür einmal dein Alter in deinem Google-Konto (Song auf youtube.com öffnen).".into(),
            Cause::LoginExpired if service.is_empty() => "Die Anmeldung ist abgelaufen – bitte neu anmelden.".into(),
            Cause::LoginExpired => format!("Die Anmeldung bei {service} ist abgelaufen – bitte neu anmelden."),
            Cause::ServiceDown if service.is_empty() => "Der Dienst ist gerade nicht erreichbar – später nochmal versuchen.".into(),
            Cause::ServiceDown => format!("{service} ist gerade nicht erreichbar – später nochmal versuchen."),
            Cause::Other => "Etwas ist schiefgelaufen – bitte nochmal versuchen.".into(),
        }
    }

    /// Ganz kurz für die Player-Leiste (unter dem Songtitel)
    pub fn short(self, service: &str) -> String {
        match self {
            Cause::Offline => "Kein Internet – WLAN prüfen".into(),
            Cause::Refused => format!("{service} blockt gerade – später nochmal versuchen"),
            Cause::Unavailable => "Nicht verfügbar oder in deinem Land gesperrt".into(),
            Cause::AgeRestricted => "Ab 18 – bei YouTube Music anmelden".into(),
            Cause::AgeUnverified => "Ab 18 – Alter im Google-Konto bestätigen".into(),
            Cause::LoginExpired => format!("Anmeldung bei {service} abgelaufen"),
            Cause::ServiceDown => format!("{service} nicht erreichbar – später nochmal"),
            Cause::Other => "Konnte nicht geladen werden – nochmal versuchen".into(),
        }
    }

    /// Kennung für den Fehlerbericht und die Admin-Übersicht
    pub fn id(self) -> &'static str {
        match self {
            Cause::Offline => "offline",
            Cause::Refused => "403",
            Cause::Unavailable => "nicht-verfuegbar",
            Cause::AgeRestricted => "ab-18",
            Cause::AgeUnverified => "altersnachweis",
            Cause::LoginExpired => "anmeldung",
            Cause::ServiceDown => "dienst",
            Cause::Other => "sonstiges",
        }
    }

    /// Name für die Admin-Übersicht
    pub fn label(self) -> &'static str {
        match self {
            Cause::Offline => "Kein Internet",
            Cause::Refused => "YouTube verweigert (403)",
            Cause::Unavailable => "Nicht verfügbar / gesperrt",
            Cause::AgeRestricted => "Ab 18",
            Cause::AgeUnverified => "Altersnachweis fehlt",
            Cause::LoginExpired => "Anmeldung abgelaufen",
            Cause::ServiceDown => "Dienst nicht erreichbar",
            Cause::Other => "Sonstiges",
        }
    }
}

/// Ursache aus der technischen Meldung erkennen (ohne Netz-Prüfung, siehe `diagnose`)
pub fn classify(detail: &str) -> Cause {
    // Adressen enthalten beliebige Zahlen (z. B. „404“ in der IP-Adresse) und sagen nichts zur Ursache
    let m = map_urls(detail, |_| String::new()).to_lowercase();
    let has = |words: &[&str]| words.iter().any(|w| if w.bytes().all(|b| b.is_ascii_digit()) { has_number(&m, w) } else { m.contains(w) });
    if has(&["altersnachweis"]) {
        return Cause::AgeUnverified;
    }
    if has(&["ab 18", "confirm your age", "age-restricted", "age restricted", "inappropriate for some users"]) {
        return Cause::AgeRestricted;
    }
    if has(&[
        "video unavailable",
        "not available in your country",
        "not made this video available",
        "blocked it in your country",
        "who has blocked it",
        "copyright",
        "private video",
        "video is private",
        "has been removed",
        "this video is not available",
        "is not available",
        "no longer available",
        "no video formats",
        "requested format is not available",
        "kein passender youtube-song",
        "nicht verfügbar",
        "gibt es nicht",
        "404",
        "not found",
    ]) {
        return Cause::Unavailable;
    }
    if has(&[
        "401",
        "unauthorized",
        "unauthenticated",
        "invalid_grant",
        "token_expired",
        "token expired",
        "invalid_refresh_token",
        "anmeldung abgelaufen",
        "anmeldung ist abgelaufen",
        "nicht angemeldet",
        "neu anmelden",
        "login required",
    ]) {
        return Cause::LoginExpired;
    }
    if has(&["403", "forbidden", "nicht freigegeben", "429", "too many requests", "not a bot", "sign in to confirm"]) {
        return Cause::Refused;
    }
    if has(&["500", "502", "503", "504", "internal server error", "bad gateway", "service unavailable", "gateway timeout", "server error"]) {
        return Cause::ServiceDown;
    }
    if network_error(&m) {
        return Cause::Offline;
    }
    Cause::Other
}

/// Steht die Zahl für sich (nicht als Teil einer längeren Zahl oder Kennung)?
fn has_number(text: &str, number: &str) -> bool {
    text.split(|c: char| !c.is_alphanumeric()).any(|word| word == number)
}

/// Jede http(s)-Adresse im Text ersetzen
fn map_urls(text: &str, replace: impl Fn(&str) -> String) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(start) = [rest.find("https://"), rest.find("http://")].into_iter().flatten().min() {
        out.push_str(&rest[..start]);
        let url = &rest[start..];
        let end = url.find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | '(' | ')' | '“' | '”')).unwrap_or(url.len());
        out.push_str(&replace(&url[..end]));
        rest = &url[end..];
    }
    out.push_str(rest);
    out
}

/// Adressen kürzen: ohne Parameter (darin stecken IP-Adresse, Schlüssel und Ablaufzeiten) und ohne
/// den wechselnden Servernamen von YouTube. So gehören gleiche Fehler auch zur selben Gruppe.
pub fn shorten_urls(text: &str) -> String {
    map_urls(text, |url| {
        let Some(query) = url.find(['?', '#']) else { return url.to_string() };
        let base = &url[..query];
        let (scheme, rest) = base.split_once("://").unwrap_or(("https", base));
        let (host, path) = rest.split_once('/').unwrap_or((rest, ""));
        let host = if host.ends_with(".googlevideo.com") { "googlevideo.com" } else { host };
        // Ein Doppelpunkt nach der Adresse gehört zum Satz („…?a=b: dns error“)
        let tail = if url.ends_with(':') { ":" } else { "" };
        format!("{scheme}://{host}/{path}{tail}")
    })
}

/// Betroffener Dienst laut technischer Meldung (leer, wenn nicht erkennbar)
pub fn service_of(detail: &str) -> &'static str {
    let m = detail.to_lowercase();
    let has = |words: &[&str]| words.iter().any(|w| m.contains(w));
    if has(&["spotify"]) {
        "Spotify"
    } else if has(&["soundcloud"]) {
        "SoundCloud"
    } else if has(&["last.fm", "lastfm", "audioscrobbler"]) {
        "Last.fm"
    } else if has(&["firebase", "firestore", "googleapis", "identitytoolkit", "securetoken"]) {
        "Der Wavely-Server"
    } else if has(&["github"]) {
        "GitHub"
    } else if has(&["youtube", "yt-dlp", "googlevideo", "ytm", "innertube"]) {
        "YouTube"
    } else {
        ""
    }
}

/// Verbindungsfehler (DNS, Verbindung, Zeitüberschreitung)
fn network_error(m: &str) -> bool {
    [
        "error sending request",
        "dns error",
        "failed to lookup",
        "no such host",
        "getaddrinfo",
        "name or service not known",
        "connection refused",
        "connection reset",
        "connection closed",
        "connection aborted",
        "verbindung abgebrochen",
        "network is unreachable",
        "timed out",
        "timeout",
        "os error 10051",
        "os error 10053",
        "os error 10054",
        "os error 10060",
        "os error 10061",
        "os error 10065",
        "os error 11001",
        "unable to download",
        "keine verbindung",
        "bist du online",
    ]
    .iter()
    .any(|w| m.contains(w))
}

/// Ursache erkennen; bei Verbindungsfehlern kurz prüfen, ob das Internet überhaupt geht
/// (dann liegt es am Dienst, sonst am fehlenden Internet)
pub async fn diagnose(detail: &str) -> Cause {
    let cause = classify(detail);
    if cause == Cause::Offline && internet_ok().await {
        return Cause::ServiceDown;
    }
    cause
}

/// Geht das Internet? (Verbindung zu zwei großen DNS-Servern, ohne DNS-Abfrage)
pub async fn internet_ok() -> bool {
    for addr in ["1.1.1.1:443", "8.8.8.8:443"] {
        if let Ok(Ok(_)) = tokio::time::timeout(Duration::from_secs(2), tokio::net::TcpStream::connect(addr)).await {
            return true;
        }
    }
    false
}

/// Ein Fehler mit Satz für die Oberfläche und technischer Meldung für den Bericht
#[derive(Clone, Debug)]
pub struct Problem {
    pub cause: Cause,
    /// Für die Oberfläche: „Was ist passiert. Was kann man tun.“
    pub text: String,
    /// Technische Meldung (nur für den Fehlerbericht)
    pub detail: String,
}

impl Problem {
    /// `what`: was nicht geklappt hat, z. B. „Die Suche hat nicht geklappt“
    pub fn new(what: &str, detail: &str, cause: Cause) -> Self {
        Self::for_service(what, detail, cause, service_of(detail))
    }

    /// Mit bekanntem Dienst (z. B. Seite von YouTube Music)
    pub fn for_service(what: &str, detail: &str, cause: Cause, service: &str) -> Self {
        let what = what.trim().trim_end_matches('.');
        // Schon ein verständlicher Satz (z. B. „E-Mail oder Passwort stimmt nicht.“)? Dann den zeigen
        let hint = if cause == Cause::Other && readable(detail) { detail.trim().to_string() } else { cause.hint(service) };
        let text = if what.is_empty() { hint } else { format!("{what}. {hint}") };
        Self { cause, text, detail: detail.trim().to_string() }
    }

    /// Ohne Netz-Prüfung (z. B. im UI-Thread)
    pub fn quick(what: &str, detail: &str) -> Self {
        Self::new(what, detail, classify(detail))
    }

    pub async fn diagnosed(what: &str, detail: &str) -> Self {
        Self::new(what, detail, diagnose(detail).await)
    }

    /// Fehlerbericht: technische Meldung mit erkannter Ursache vorne (für die Admin-Übersicht)
    pub fn report(&self, area: &str) {
        if self.worth_reporting() {
            crate::errorlog::report(area, &self.report_message());
        }
    }

    pub fn report_with(&self, area: &str, context: String) {
        if self.worth_reporting() {
            crate::errorlog::report_with(area, &self.report_message(), Some(context));
        }
    }

    /// „Ab 18 – bitte anmelden“ ist kein Fehler von Wavely, sondern nur ein Hinweis. Mit
    /// Anmeldung wird daraus „Anmeldung abgelaufen“ und weiter gemeldet.
    pub fn worth_reporting(&self) -> bool {
        !matches!(self.cause, Cause::AgeRestricted | Cause::AgeUnverified)
    }

    fn report_message(&self) -> String {
        let detail = if self.detail.is_empty() { self.text.as_str() } else { self.detail.as_str() };
        format!("[{}] {detail}", self.cause.id())
    }
}

/// Ist die Meldung schon ein Satz für Menschen (ohne Technik)?
pub fn readable(detail: &str) -> bool {
    let d = detail.trim();
    let m = d.to_lowercase();
    let technical = ["error", "http", "{", "::", "status", "json", "failed", "yt-dlp", "os error", "panicked", "unwrap"]
        .iter()
        .any(|w| m.contains(w));
    let mut digits = 0;
    let long_number = d.chars().any(|c| {
        digits = if c.is_ascii_digit() { digits + 1 } else { 0 };
        digits >= 3
    });
    !d.is_empty() && d.len() < 200 && !technical && !long_number && (d.contains(" – ") || d.ends_with(['.', '!', '?']))
}

/// Ursache aus einem Fehlerbericht lesen (vorne „[kennung] “, sonst aus dem Text erkennen)
pub fn cause_of_report(message: &str) -> Cause {
    if let Some(rest) = message.strip_prefix('[') {
        if let Some((id, _)) = rest.split_once(']') {
            for cause in [
                Cause::Offline,
                Cause::Refused,
                Cause::Unavailable,
                Cause::AgeRestricted,
                Cause::AgeUnverified,
                Cause::LoginExpired,
                Cause::ServiceDown,
                Cause::Other,
            ] {
                if cause.id() == id {
                    return cause;
                }
            }
        }
    }
    classify(message)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn causes() {
        assert_eq!(classify("YouTube hat den Song nicht freigegeben (Fehler 403, auch mit neuer Adresse)"), Cause::Refused);
        assert_eq!(classify("yt-dlp: ERROR: [youtube] abc: Video unavailable. This content isn't available."), Cause::Unavailable);
        assert_eq!(classify("yt-dlp: ERROR: [youtube] abc: The uploader has not made this video available in your country"), Cause::Unavailable);
        assert_eq!(classify("yt-dlp: ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate for some users."), Cause::AgeRestricted);
        assert_eq!(classify("yt-dlp: ERROR: [youtube] abc: Sign in to confirm you’re not a bot"), Cause::Refused);
        assert_eq!(classify("error sending request for url (https://music.youtube.com/): dns error: failed to lookup address information"), Cause::Offline);
        assert_eq!(classify("Spotify antwortete mit 401 Unauthorized"), Cause::LoginExpired);
        assert_eq!(classify("Firebase antwortete mit 503 Service Unavailable"), Cause::ServiceDown);
        assert_eq!(classify("irgendwas"), Cause::Other);
    }

    /// Zahlen in Adressen sind keine Fehlercodes (#137: „404“ in der IP-Adresse)
    #[test]
    fn urls_do_not_decide_the_cause() {
        let e = "error sending request for url (https://rr2---sn-2oh0j5-53.googlevideo.com/videoplayback?expire=1&ip=2001%3Adb8%3A4040%3A2800&dur=403.401)";
        assert_eq!(classify(e), Cause::Offline);
        assert_eq!(service_of(e), "YouTube");
        assert_eq!(shorten_urls(e), "error sending request for url (https://googlevideo.com/videoplayback)");
        assert_eq!(shorten_urls("a https://x.de/b?c=d: dns error, https://y.de/z"), "a https://x.de/b: dns error, https://y.de/z");
        assert_eq!(classify("HTTP 14041"), Cause::Other);
        assert_eq!(classify("YouTube liefert den Song gerade nicht (HTTP 404)"), Cause::Unavailable);
    }

    #[test]
    fn readable_messages() {
        assert!(readable("E-Mail oder Passwort stimmt nicht."));
        assert!(readable("SoundCloud-Anmeldung abgelaufen – bitte neu anmelden"));
        assert!(!readable("Spotify antwortete mit 500: {\"error\"}"));
        let p = Problem::quick("Anmeldung hat nicht geklappt", "E-Mail oder Passwort stimmt nicht.");
        assert_eq!(p.text, "Anmeldung hat nicht geklappt. E-Mail oder Passwort stimmt nicht.");
    }

    #[test]
    fn texts() {
        let p = Problem::quick("„Song“ konnte nicht geladen werden", "HTTP 403");
        assert_eq!(p.text, "„Song“ konnte nicht geladen werden. Der Zugriff wird gerade verweigert – in ein paar Minuten nochmal versuchen.");
        let p = Problem::quick("", "YouTube hat den Song nicht freigegeben (Fehler 403)");
        assert_eq!(p.text, "YouTube blockt gerade – in ein paar Minuten nochmal versuchen.");
        assert!(!p.text.contains("403"));
        assert_eq!(cause_of_report(&p.report_message()), Cause::Refused);
    }
}
