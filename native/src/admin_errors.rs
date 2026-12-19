//! Admins: Übersicht der automatischen Fehlerberichte (Sammlung „errors“ in Firestore).
//! Gleiche Fehler werden zusammengefasst (Bereich + Meldung ohne Song-IDs), mit Anzahl,
//! betroffenen Versionen, Zeitraum und Beispiel-Songs. Filter nach Zeitraum, Bereich und Version.
//! „Als erledigt markieren“ speichert den Zeitpunkt in errorStatus/{Schlüssel}; kommt der Fehler
//! danach wieder, steht er als „wieder aufgetreten“ wieder in der Liste.
//! Optional: Ticket im Eingang von Wavely Tickets anlegen (nur wenn der Ordner existiert).

use std::{
    collections::{BTreeSet, HashMap},
    sync::Arc,
};

use serde_json::{json, Value};

use crate::{
    nav::PageKind,
    pages::{CardData, PageData, RowData, Target},
    problem::{cause_of_report, Cause},
    App,
};

/// Zeiträume (Tage, Beschriftung)
const RANGES: &[(u32, &str)] = &[(1, "Letzte 24 Stunden"), (7, "Letzte 7 Tage"), (30, "Letzte 30 Tage"), (90, "Letzte 90 Tage")];
/// Höchstens so viele Berichte laden
const LIMIT: u32 = 3000;

#[derive(Clone, Debug, Default)]
pub struct Report {
    pub area: String,
    pub message: String,
    pub context: String,
    pub version: String,
    /// RFC 3339 (UTC), lässt sich als Text vergleichen
    pub created_at: String,
}

/// Erledigt-Markierung einer Gruppe
#[derive(Clone, Debug, Default)]
pub struct Status {
    pub resolved_at: String,
}

pub struct ReportsView {
    /// Geladene Berichte (None = noch nicht geladen), Fehler beim Laden
    pub reports: Option<Result<Vec<Report>, String>>,
    pub status: HashMap<String, Status>,
    pub loading: bool,
    /// Für diesen Zeitraum (Tage) sind die Berichte geladen
    pub loaded_days: u32,
    pub days: u32,
    /// "" = alle
    pub area: String,
    pub version: String,
    /// "open" | "all" | "done"
    pub show: String,
}

impl Default for ReportsView {
    fn default() -> Self {
        Self {
            reports: None,
            status: HashMap::new(),
            loading: false,
            loaded_days: 0,
            days: 7,
            area: String::new(),
            version: String::new(),
            show: "open".into(),
        }
    }
}

/// Zusammengefasste Fehler
#[derive(Clone, Debug)]
pub struct Group {
    pub key: String,
    pub area: String,
    pub cause: Cause,
    /// Meldung ohne Ursachen-Kennung (eine Beispiel-Meldung)
    pub message: String,
    pub count: usize,
    pub versions: BTreeSet<String>,
    pub first: String,
    pub last: String,
    pub songs: Vec<String>,
    /// Erledigt markiert (Zeitpunkt) und seitdem nicht mehr aufgetreten
    pub resolved: Option<String>,
    /// Nach „erledigt“ wieder aufgetreten (Anzahl seitdem)
    pub again: usize,
}

/// Meldung zum Gruppieren: Ursachen-Kennung, Song-IDs, Titel in „…“ und lange Zahlen entfernen
pub fn normalize(message: &str) -> String {
    let message = crate::problem::shorten_urls(strip_cause(message));
    let mut out = String::new();
    let mut in_quote = false;
    for c in message.chars() {
        if c == '„' && !in_quote {
            in_quote = true;
            out.push_str("„…");
        } else if c == '“' && in_quote {
            in_quote = false;
            out.push('“');
        } else if !in_quote {
            out.push(c);
        }
    }
    // Wörter, die wie IDs aussehen (YouTube-IDs, Hashes, Zahlen ab 5 Stellen), ersetzen
    out.split(' ')
        .map(|word| {
            let core = word.trim_matches(|c: char| !c.is_alphanumeric() && c != '_' && c != '-');
            let digits = core.chars().filter(char::is_ascii_digit).count();
            let letters = core.chars().filter(|c| c.is_alphabetic()).count();
            let id_like = core.len() >= 8 && digits > 0 && letters > 0 && core.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-');
            if id_like || (digits >= 5 && digits == core.len()) {
                word.replace(core, "…")
            } else {
                word.to_string()
            }
        })
        .collect::<Vec<_>>()
        .join(" ")
        .trim()
        .to_string()
}

/// „[403] YouTube …“ → „YouTube …“
fn strip_cause(message: &str) -> &str {
    if let Some(rest) = message.strip_prefix('[') {
        if let Some((id, rest)) = rest.split_once("] ") {
            if !id.contains(' ') && id.len() <= 20 {
                return rest;
            }
        }
    }
    message
}

/// Schlüssel einer Gruppe (Dokument-ID in errorStatus)
pub fn group_key(area: &str, message: &str) -> String {
    crate::account::fnv_hash(&format!("{area}\n{}", normalize(message)))
}

/// Song aus dem Zusammenhang („Song youtube:abc „Titel“ von X“ / „Seite …, Song quelle:id „Titel““)
fn song_of(context: &str) -> Option<String> {
    let start = context.find("Song ")? + 5;
    let rest = &context[start..];
    let title_start = rest.find('„')?;
    let title_end = rest[title_start..].find('“')? + title_start;
    let title = &rest[title_start + '„'.len_utf8()..title_end];
    let after = &rest[title_end + '“'.len_utf8()..];
    let artist = after.strip_prefix(" von ").map(|a| a.split(',').next().unwrap_or(a).trim()).filter(|a| !a.is_empty() && *a != "?");
    Some(match artist {
        Some(artist) => format!("{title} – {artist}"),
        None => title.to_string(),
    })
}

/// Berichte zusammenfassen (neueste Gruppe zuerst)
pub fn group(reports: &[Report], status: &HashMap<String, Status>) -> Vec<Group> {
    let mut groups: HashMap<String, Group> = HashMap::new();
    for r in reports {
        let key = group_key(&r.area, &r.message);
        let g = groups.entry(key.clone()).or_insert_with(|| Group {
            key: key.clone(),
            area: r.area.clone(),
            cause: cause_of_report(&r.message),
            message: strip_cause(&r.message).to_string(),
            count: 0,
            versions: BTreeSet::new(),
            first: r.created_at.clone(),
            last: r.created_at.clone(),
            songs: Vec::new(),
            resolved: None,
            again: 0,
        });
        g.count += 1;
        if !r.version.is_empty() {
            g.versions.insert(r.version.clone());
        }
        if r.created_at < g.first {
            g.first = r.created_at.clone();
        }
        if r.created_at > g.last {
            g.last = r.created_at.clone();
            g.message = strip_cause(&r.message).to_string();
        }
        if let Some(song) = song_of(&r.context) {
            if g.songs.len() < 3 && !g.songs.contains(&song) {
                g.songs.push(song);
            }
        }
        if let Some(s) = status.get(&key) {
            if r.created_at > s.resolved_at {
                g.again += 1;
            }
        }
    }
    let mut list: Vec<Group> = groups
        .into_values()
        .map(|mut g| {
            if let Some(s) = status.get(&g.key) {
                if g.again == 0 {
                    g.resolved = Some(s.resolved_at.clone());
                }
            }
            g
        })
        .collect();
    list.sort_by(|a, b| b.last.cmp(&a.last).then(b.count.cmp(&a.count)));
    list
}

/// Versionen absteigend sortieren (1.0.10 nach 1.0.9)
fn version_sort(versions: &mut [String]) {
    let parse = |v: &str| -> Vec<u64> { v.split(['.', '-']).map(|p| p.chars().filter(char::is_ascii_digit).collect::<String>().parse().unwrap_or(0)).collect() };
    versions.sort_by(|a, b| parse(b).cmp(&parse(a)).then(b.cmp(a)));
}

/// „2026-12-04T10:15:00Z“ → „04.12. 10:15 UTC“
fn short_time(ts: &str) -> String {
    let date = ts.get(5..10).map(|md| format!("{}.{}.", &md[3..5], &md[0..2])).unwrap_or_default();
    let time = ts.get(11..16).unwrap_or("");
    format!("{date} {time} UTC").trim().to_string()
}

fn option(id: String, title: &str) -> CardData {
    CardData { title: title.into(), subtitle: String::new(), art: None, round: false, target: Target::Action(id) }
}

/// Ordner „Tickets/Eingang“ von Wavely Tickets (nur auf dem Rechner der Entwicklerin)
fn ticket_inbox() -> Option<std::path::PathBuf> {
    let dir = std::path::PathBuf::from(std::env::var_os("USERPROFILE")?).join("Documents").join("Tickets").join("Eingang");
    dir.is_dir().then_some(dir)
}

/// Die Seite (aus dem geladenen Stand; lädt bei Bedarf nach)
pub fn page(app: &Arc<App>) -> PageData {
    let mut p = PageData::default();
    p.title("Fehlerberichte");
    let view = app.error_reports.lock().unwrap();
    let need_load = !view.loading && (view.reports.is_none() || view.loaded_days < view.days);
    let reports = match &view.reports {
        Some(Ok(list)) => list.clone(),
        Some(Err(e)) if !view.loading => {
            let e = e.clone();
            drop(view);
            p.error("Der Wavely-Server", "Die Fehlerberichte konnten nicht geladen werden", &e);
            if e.contains("verweigert") {
                p.text("Firebase verweigert das Lesen: Die neuen Firestore-Regeln (firebase/firestore.rules, Abschnitte „errors“ und „errorStatus“) müssen erst veröffentlicht werden.");
            }
            return p;
        }
        _ => Vec::new(),
    };
    if need_load || view.loading {
        drop(view);
        if need_load {
            load(app);
        }
        p.message("Fehlerberichte werden geladen…");
        return p;
    }

    // Nur Berichte im gewählten Zeitraum
    let since = since_timestamp(view.days);
    let in_range: Vec<Report> = reports.into_iter().filter(|r| r.created_at >= since).collect();
    let mut areas: Vec<String> = in_range.iter().map(|r| r.area.clone()).collect::<BTreeSet<_>>().into_iter().collect();
    areas.sort();
    let mut versions: Vec<String> = in_range.iter().map(|r| r.version.clone()).filter(|v| !v.is_empty()).collect::<BTreeSet<_>>().into_iter().collect();
    version_sort(&mut versions);
    let filtered: Vec<Report> = in_range
        .iter()
        .filter(|r| view.area.is_empty() || r.area == view.area)
        .filter(|r| view.version.is_empty() || r.version == view.version)
        .cloned()
        .collect();
    let groups = group(&filtered, &view.status);
    let open = groups.iter().filter(|g| g.resolved.is_none()).count();
    let shown: Vec<&Group> = groups
        .iter()
        .filter(|g| match view.show.as_str() {
            "done" => g.resolved.is_some(),
            "all" => true,
            _ => g.resolved.is_none(),
        })
        .collect();

    let select = |p: &mut PageData, key: &str, title: &str, options: Vec<(String, String)>, current: &str| {
        let label = options.iter().find(|(v, _)| v == current).map(|(_, l)| l.clone()).unwrap_or_else(|| current.to_string());
        p.rows.push(RowData {
            kind: "select",
            label,
            text: title.into(),
            cards: options.iter().map(|(v, l)| option(format!("errors-{key}={v}"), l)).collect(),
            ..Default::default()
        });
    };
    select(&mut p, "days", "Zeitraum", RANGES.iter().map(|(d, l)| (d.to_string(), l.to_string())).collect(), &view.days.to_string());
    let mut area_options = vec![(String::new(), "Alle Bereiche".to_string())];
    area_options.extend(areas.iter().map(|a| (a.clone(), area_label(a))));
    select(&mut p, "area", "Bereich", area_options, &view.area);
    let mut version_options = vec![(String::new(), "Alle Versionen".to_string())];
    version_options.extend(versions.iter().map(|v| (v.clone(), format!("Wavely {v}"))));
    select(&mut p, "version", "Version", version_options, &view.version);
    select(
        &mut p,
        "show",
        "Anzeigen",
        vec![("open".into(), "Offene".into()), ("all".into(), "Alle".into()), ("done".into(), "Erledigte".into())],
        &view.show,
    );
    let total: usize = groups.iter().map(|g| g.count).sum();
    let capped = in_range.len() as u32 >= LIMIT;
    p.rows.push(RowData {
        kind: "setting",
        label: "button".into(),
        text: format!("{total} Berichte · {} Fehlerarten · {open} offen", groups.len()),
        subtext: if capped { format!("Nur die neuesten {LIMIT} Berichte geladen") } else { "Gleiche Fehler sind zusammengefasst".into() },
        cards: vec![option("errors-reload".into(), "Neu laden")],
        ..Default::default()
    });
    p.spacer();
    if shown.is_empty() {
        p.message(match view.show.as_str() {
            "done" => "Keine erledigten Fehler in diesem Zeitraum.",
            _ if groups.is_empty() => "Keine Fehlerberichte in diesem Zeitraum.",
            _ => "Alles erledigt – keine offenen Fehler.",
        });
    }
    let inbox = ticket_inbox().is_some();
    for g in shown {
        let mut lines = vec![format!(
            "{} · {} · {}",
            area_label(&g.area),
            g.cause.label(),
            if g.versions.is_empty() { "Version unbekannt".to_string() } else {
                let mut v: Vec<String> = g.versions.iter().cloned().collect();
                version_sort(&mut v);
                format!("Version {}", v.join(", "))
            }
        )];
        lines.push(if g.first == g.last { format!("Am {}", short_time(&g.first)) } else { format!("Vom {} bis {}", short_time(&g.first), short_time(&g.last)) });
        if !g.songs.is_empty() {
            lines.push(format!("Songs: {}", g.songs.join(" · ")));
        }
        let badge = if g.resolved.is_some() {
            "Erledigt".to_string()
        } else if g.again > 0 {
            format!("Wieder aufgetreten ({}×)", g.again)
        } else {
            String::new()
        };
        let mut buttons = vec![if g.resolved.is_some() {
            option(format!("errors-reopen:{}", g.key), "Wieder öffnen")
        } else {
            option(format!("errors-resolve:{}", g.key), "Als erledigt markieren")
        }];
        buttons.push(option(format!("errors-copy:{}", g.key), "Kopieren"));
        if inbox {
            buttons.push(option(format!("errors-ticket:{}", g.key), "Ticket anlegen"));
        }
        p.rows.push(RowData {
            kind: "report",
            text: g.message.clone(),
            subtext: lines.join("\n"),
            label: badge,
            number: g.count as i32,
            cards: buttons,
            ..Default::default()
        });
    }
    p.spacer();
    p
}

fn area_label(area: &str) -> String {
    match area {
        "wiedergabe" => "Wiedergabe".into(),
        "seite" => "Seite".into(),
        "meldung" => "Meldung".into(),
        "absturz" => "Absturz".into(),
        "anmeldung" => "Anmeldung".into(),
        "konto" => "Konto".into(),
        "playlist" => "Playlist".into(),
        "radio" => "Radio".into(),
        "like" => "Gefällt mir".into(),
        "update" => "Update".into(),
        "zusammen" => "Zusammen hören".into(),
        "offline" => "Offline".into(),
        "feedback" => "Feedback".into(),
        "einstellungen" => "Einstellungen".into(),
        other => {
            let mut c = other.chars();
            c.next().map(|f| f.to_uppercase().collect::<String>() + c.as_str()).unwrap_or_default()
        }
    }
}

/// Zeitpunkt vor `days` Tagen als RFC 3339 (UTC)
fn since_timestamp(days: u32) -> String {
    let now = crate::store::now_ms() / 1000;
    crate::account::format_timestamp(now.saturating_sub(days as u64 * 86_400))
}

/// Berichte und Erledigt-Markierungen im Hintergrund laden
fn load(app: &Arc<App>) {
    let days = {
        let mut view = app.error_reports.lock().unwrap();
        if view.loading {
            return;
        }
        view.loading = true;
        view.days
    };
    let app = app.clone();
    app.rt.clone().spawn(async move {
        let since = since_timestamp(days);
        let result = app.account.fetch_errors(&since, LIMIT).await;
        let status = app.account.list_docs("errorStatus").await;
        {
            let mut view = app.error_reports.lock().unwrap();
            view.loading = false;
            match result {
                Ok(list) => {
                    view.reports = Some(Ok(list.iter().map(report_from).collect()));
                    view.loaded_days = days;
                }
                Err(e) => {
                    view.reports = Some(Err(e));
                    view.loaded_days = 0;
                }
            }
            if let Ok(status) = status {
                view.status = status
                    .iter()
                    .filter_map(|s| Some((s["key"].as_str()?.to_string(), Status { resolved_at: s["resolvedAt"].as_str().unwrap_or("").to_string() })))
                    .collect();
            }
        }
        let a = app.clone();
        let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, PageKind::ErrorReports)));
    });
}

fn report_from(v: &Value) -> Report {
    let s = |k: &str| v[k].as_str().unwrap_or("").to_string();
    Report { area: s("area"), message: s("message"), context: s("context"), version: s("version"), created_at: s("createdAt") }
}

impl App {
    /// Knöpfe und Auswahl der Seite „Fehlerberichte“ (nur Admins)
    pub fn error_reports_action(self: &Arc<Self>, action: &str) -> bool {
        if !action.starts_with("errors-") {
            return false;
        }
        if !self.account.admin.load(std::sync::atomic::Ordering::Relaxed) {
            return true;
        }
        if action == "errors-open" {
            self.open(PageKind::ErrorReports);
            return true;
        }
        if action == "errors-reload" {
            {
                let mut view = self.error_reports.lock().unwrap();
                view.reports = None;
                view.loaded_days = 0;
            }
            self.refresh_if_showing(|p| matches!(p, PageKind::ErrorReports));
            return true;
        }
        if let Some((key, value)) = action.strip_prefix("errors-").and_then(|a| a.split_once('=')) {
            {
                let mut view = self.error_reports.lock().unwrap();
                match key {
                    "days" => view.days = value.parse().unwrap_or(7),
                    "area" => view.area = value.to_string(),
                    "version" => view.version = value.to_string(),
                    "show" => view.show = value.to_string(),
                    _ => {}
                }
            }
            self.refresh_if_showing(|p| matches!(p, PageKind::ErrorReports));
            return true;
        }
        let Some((command, key)) = action.strip_prefix("errors-").and_then(|a| a.split_once(':')) else { return true };
        let key = key.to_string();
        match command {
            "resolve" => self.error_group_resolve(key, true),
            "reopen" => self.error_group_resolve(key, false),
            "copy" => {
                if let Some(g) = self.error_group(&key) {
                    crate::host::copy_text(&group_text(&g));
                    self.toast("Fehler in die Zwischenablage kopiert", false);
                }
            }
            "ticket" => {
                if let Some(g) = self.error_group(&key) {
                    match write_ticket(&g) {
                        Ok(()) => self.toast("Ticket im Eingang von Wavely Tickets angelegt", false),
                        Err(e) => self.toast_problem("admin", "Das Ticket konnte nicht angelegt werden", &e),
                    }
                }
            }
            _ => {}
        }
        true
    }

    /// Gruppe aus dem geladenen Stand (mit den aktuellen Filtern)
    fn error_group(&self, key: &str) -> Option<Group> {
        let view = self.error_reports.lock().unwrap();
        let reports = view.reports.as_ref()?.as_ref().ok()?;
        let since = since_timestamp(view.days);
        let list: Vec<Report> = reports.iter().filter(|r| r.created_at >= since && group_key(&r.area, &r.message) == key).cloned().collect();
        group(&list, &view.status).into_iter().next()
    }

    /// Als erledigt markieren (Zeitpunkt jetzt) oder wieder öffnen
    fn error_group_resolve(self: &Arc<Self>, key: String, resolved: bool) {
        let now = crate::account::format_timestamp(crate::store::now_ms() / 1000);
        // Sofort anzeigen, im Hintergrund speichern
        let before = {
            let mut view = self.error_reports.lock().unwrap();
            let before = view.status.get(&key).cloned();
            if resolved {
                view.status.insert(key.clone(), Status { resolved_at: now.clone() });
            } else {
                view.status.remove(&key);
            }
            before
        };
        self.refresh_if_showing(|p| matches!(p, PageKind::ErrorReports));
        let app = self.clone();
        self.rt.spawn(async move {
            let path = format!("errorStatus/{key}");
            let result = if resolved {
                app.account.set_doc(&path, &json!({ "key": key, "resolvedAt": now, "version": env!("CARGO_PKG_VERSION") }), false).await
            } else {
                app.account.delete_doc(&path).await
            };
            if let Err(e) = result {
                {
                    let mut view = app.error_reports.lock().unwrap();
                    match before {
                        Some(s) => view.status.insert(key.clone(), s),
                        None => view.status.remove(&key),
                    };
                }
                let a = app.clone();
                let _ = slint::invoke_from_event_loop(move || a.refresh_if_showing(|p| matches!(p, PageKind::ErrorReports)));
                let a = app.clone();
                app.toast_problem_retry("admin", "Die Markierung konnte nicht gespeichert werden", &e, Some(move || a.error_group_resolve(key.clone(), resolved)));
            }
        });
    }
}

/// Gruppe als Text (Zwischenablage, Ticket)
fn group_text(g: &Group) -> String {
    let mut versions: Vec<String> = g.versions.iter().cloned().collect();
    version_sort(&mut versions);
    let mut text = format!(
        "Fehler: {}\nBereich: {}\nUrsache: {}\nAnzahl: {}\nVersionen: {}\nZeitraum: {} bis {}",
        g.message,
        area_label(&g.area),
        g.cause.label(),
        g.count,
        if versions.is_empty() { "unbekannt".into() } else { versions.join(", ") },
        short_time(&g.first),
        short_time(&g.last),
    );
    if !g.songs.is_empty() {
        text.push_str(&format!("\nBeispiel-Songs: {}", g.songs.join(" · ")));
    }
    text
}

/// Ticket als JSON in den Eingang von Wavely Tickets legen (erst .tmp, dann umbenennen)
fn write_ticket(g: &Group) -> Result<(), String> {
    let dir = ticket_inbox().ok_or("Ordner Tickets/Eingang nicht gefunden")?;
    let title: String = format!("Fehler ({}): {}", area_label(&g.area), normalize(&g.message)).chars().take(120).collect();
    let ticket = json!({
        "action": "create",
        "title": title,
        "kind": "bug",
        "priority": if g.count >= 20 { "high" } else { "normal" },
        "status": "new",
        "description": format!("Aus den automatischen Fehlerberichten (Admin-Übersicht in Wavely):\n\n{}", group_text(g)),
    });
    let name = format!("fehler-{}-{}", g.key, crate::store::now_ms());
    let tmp = dir.join(format!("{name}.tmp"));
    std::fs::write(&tmp, serde_json::to_string_pretty(&ticket).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
    std::fs::rename(&tmp, dir.join(format!("{name}.json"))).map_err(|e| e.to_string())
}

/// Testmodus (WAVELY_TEST_STEPS „admin-demo“): Übersicht mit Beispiel-Berichten öffnen
pub fn demo(app: &Arc<App>) {
    app.account.admin.store(true, std::sync::atomic::Ordering::Relaxed);
    let now = crate::store::now_ms() / 1000;
    let at = |hours: u64| crate::account::format_timestamp(now - hours * 3600);
    let r = |area: &str, message: &str, version: &str, hours: u64, context: &str| Report {
        area: area.into(),
        message: message.into(),
        context: context.into(),
        version: version.into(),
        created_at: at(hours),
    };
    let reports = vec![
        r("wiedergabe", "[403] YouTube hat den Song nicht freigegeben (HTTP 403, auch mit neuer Adresse)", "1.0.2", 2, "Song youtube:abcdefghijk „Blinding Lights“ von The Weeknd"),
        r("wiedergabe", "[403] YouTube hat den Song nicht freigegeben (HTTP 403, auch mit neuer Adresse)", "1.0.1", 30, "Song youtube:bbcdefghijk „Levitating“ von Dua Lipa"),
        r("wiedergabe", "[403] YouTube hat den Song nicht freigegeben (HTTP 403, auch mit neuer Adresse)", "1.0.2", 5, "Song youtube:cbcdefghijk „Flowers“ von Miley Cyrus"),
        r("wiedergabe", "[nicht-verfuegbar] yt-dlp: ERROR: [youtube] dQw4w9WgXcQ: Video unavailable. This content isn't available.", "1.0.2", 8, "Song youtube:dQw4w9WgXcQ „Ein alter Song“ von Jemand"),
        r("seite", "[offline] error sending request for url (https://music.youtube.com/youtubei/v1/search): dns error", "1.0.2", 20, "Seite youtube"),
        r("anmeldung", "[anmeldung] Spotify antwortete mit 401 Unauthorized", "1.0.1", 60, "Seite settings"),
    ];
    {
        let mut view = app.error_reports.lock().unwrap();
        view.reports = Some(Ok(reports));
        view.loaded_days = 90;
        view.days = 7;
        let key = group_key("anmeldung", "[anmeldung] Spotify antwortete mit 401 Unauthorized");
        view.status.insert(key, Status { resolved_at: at(1) });
    }
    app.open(PageKind::ErrorReports);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes() {
        assert_eq!(
            normalize("[nicht-verfuegbar] yt-dlp: ERROR: [youtube] dQw4w9WgXcQ: Video unavailable"),
            "yt-dlp: ERROR: [youtube] …: Video unavailable"
        );
        assert_eq!(normalize("„Song A“ konnte nicht geladen werden"), normalize("„Anderer Song“ konnte nicht geladen werden"));
        assert_eq!(group_key("wiedergabe", "[403] YouTube (HTTP 403)"), group_key("wiedergabe", "YouTube (HTTP 403)"));
        assert_ne!(group_key("wiedergabe", "x"), group_key("seite", "x"));
    }

    #[test]
    fn groups() {
        let r = |msg: &str, version: &str, at: &str, ctx: &str| Report {
            area: "wiedergabe".into(),
            message: msg.into(),
            context: ctx.into(),
            version: version.into(),
            created_at: at.into(),
        };
        let reports = vec![
            r("[403] YouTube hat den Song nicht freigegeben (HTTP 403)", "1.0.1", "2026-12-01T10:00:00Z", "Song youtube:abc „Eins“ von Künstler"),
            r("[403] YouTube hat den Song nicht freigegeben (HTTP 403)", "1.0.2", "2026-12-03T10:00:00Z", "Seite home, Song youtube:def „Zwei“"),
            r("[offline] error sending request", "1.0.2", "2026-12-02T10:00:00Z", ""),
        ];
        let groups = group(&reports, &HashMap::new());
        assert_eq!(groups.len(), 2);
        let g = &groups[0];
        assert_eq!(g.count, 2);
        assert_eq!(g.cause, Cause::Refused);
        assert_eq!(g.versions.iter().cloned().collect::<Vec<_>>(), vec!["1.0.1", "1.0.2"]);
        assert_eq!(g.songs, vec!["Eins – Künstler", "Zwei"]);
        assert_eq!(g.first, "2026-12-01T10:00:00Z");

        // Erledigt vor dem letzten Bericht → wieder aufgetreten
        let mut status = HashMap::new();
        status.insert(g.key.clone(), Status { resolved_at: "2026-12-02T00:00:00Z".into() });
        let again = group(&reports, &status);
        let g2 = again.iter().find(|x| x.key == g.key).unwrap();
        assert_eq!(g2.again, 1);
        assert!(g2.resolved.is_none());
        status.insert(g.key.clone(), Status { resolved_at: "2026-12-04T00:00:00Z".into() });
        assert!(group(&reports, &status).iter().find(|x| x.key == g.key).unwrap().resolved.is_some());
    }

    #[test]
    fn versions_sorted() {
        let mut v = vec!["1.0.9".to_string(), "1.0.10".into(), "1.0.2-test.2".into()];
        version_sort(&mut v);
        assert_eq!(v, vec!["1.0.10", "1.0.9", "1.0.2-test.2"]);
    }
}
