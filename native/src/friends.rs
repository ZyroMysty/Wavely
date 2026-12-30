//! Freunde: Freundescode, Anfragen, Freundesliste, was Freunde gerade hören, Songs/Playlists
//! schicken und zu „Zusammen hören“ einladen. Alles über Firestore (Regeln: firebase/firestore.rules):
//!  friendcodes/{CODE}        – Freundescode → { uid, name } (nur einzeln abrufbar, nicht auflistbar)
//!  friendships/{a}_{b}       – Freundschaft (UIDs sortiert), lesen/löschen nur die beiden
//!  inbox/{id}                – Nachrichten an jemanden: Anfrage (ID req_{von}_{an}), Song, Playlist,
//!                              Einladung. Songs usw. nur unter Freunden, Anfragen nicht an Blockierer
//!  activity/{uid}            – was ich gerade höre; lesen nur Freunde
//!  users/{uid}/blocks/{uid}  – wen ich blockiert habe (nur ich)
//!
//! Sparsam: Die eigene Aktivität wird nur bei Songwechsel, Play/Pause, größeren Sprüngen und
//! alle 10 Minuten (für „online“) geschrieben. Nachrichten werden im ohnehin laufenden
//! Abgleich (jede Minute, eine Abfrage) geholt, die Aktivität der Freunde nur, solange die
//! Freunde-Seite offen ist (alle 30 Sekunden).

use std::{
    collections::{HashMap, HashSet},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex,
    },
};

use serde_json::{json, Value};

use crate::{
    account::{doc_name, fnv_hash, to_fields, Account},
    icon,
    nav::PageKind,
    pages::{CardData, PageData, RowData, Target},
    player::Track,
    store::now_ms,
    App,
};

const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
/// So lange gilt jemand nach dem letzten Lebenszeichen als online
const ONLINE_MS: u64 = 15 * 60_000;
/// Lebenszeichen, auch wenn sich nichts ändert
const HEARTBEAT_MS: u64 = 10 * 60_000;
/// Aktivität der Freunde neu holen, solange die Seite offen ist
const POLL_SECS: u64 = 30;
/// Ältere Einladungen zu „Zusammen hören“ sind sicher vorbei
const INVITE_MAX_AGE: u64 = 3 * 3_600_000;
/// Höchstens so viele Songs einer Playlist verschicken (Firestore: 1 MB je Dokument)
pub const MAX_PLAYLIST: usize = 300;

#[derive(Clone, Debug)]
pub struct Friend {
    pub uid: String,
    pub name: String,
}

#[derive(Clone, Debug, Default)]
pub struct Activity {
    pub name: String,
    /// Letztes Lebenszeichen (ms)
    pub seen: u64,
    pub track: Option<Track>,
    pub playing: bool,
    pub position: f64,
    /// Wann `position` galt (ms)
    pub at: u64,
    /// Offener „Zusammen hören“-Raum
    pub room: Option<String>,
}

/// Eintrag in inbox/
#[derive(Clone, Debug)]
pub struct Message {
    pub id: String,
    /// "request" | "song" | "playlist" | "invite"
    pub kind: String,
    pub from: String,
    pub from_name: String,
    pub to: String,
    /// Nur bei Anfragen: Name des Empfängers (für „Gesendete Anfragen“)
    pub to_name: String,
    pub at: u64,
    pub track: Option<Track>,
    pub playlist: Option<(String, Vec<Track>)>,
    pub room: Option<String>,
    /// Einladung zu einer gemeinsamen Playlist: (ID, Name)
    pub shared: Option<(String, String)>,
}

/// Zuletzt geschriebene eigene Aktivität
#[derive(Clone)]
struct Shared {
    key: String,
    at: u64,
    position: f64,
    playing: bool,
}

#[derive(Default)]
pub struct Friends {
    pub friends: Mutex<Vec<Friend>>,
    /// Nachrichten an mich (Anfragen, Songs, Playlists, Einladungen)
    pub inbox: Mutex<Vec<Message>>,
    /// Meine offenen Anfragen
    pub outgoing: Mutex<Vec<Message>>,
    pub blocked: Mutex<Vec<Friend>>,
    pub activity: Mutex<HashMap<String, Activity>>,
    pub code: Mutex<Option<String>>,
    pub loaded: AtomicBool,
    /// Letzter Fehler beim Laden (für die Seite)
    pub error: Mutex<Option<String>>,
    /// Schon gesehene Nachrichten (None = noch nie geladen: dann keine Meldungen)
    known: Mutex<Option<HashSet<String>>>,
    /// Zuletzt geschrieben (None = nichts; key "hidden" = Dokument gelöscht)
    shared: Mutex<Option<Shared>>,
    share_token: AtomicU64,
    polling: AtomicBool,
    last_fetch: AtomicU64,
    tick: AtomicU64,
    /// Spamschutz: was ich in dieser Sitzung geschickt habe
    limiter: Mutex<crate::spam::Limiter>,
}

impl Friends {
    pub fn reset(&self) {
        self.friends.lock().unwrap().clear();
        self.inbox.lock().unwrap().clear();
        self.outgoing.lock().unwrap().clear();
        self.blocked.lock().unwrap().clear();
        self.activity.lock().unwrap().clear();
        *self.code.lock().unwrap() = None;
        *self.error.lock().unwrap() = None;
        *self.known.lock().unwrap() = None;
        *self.shared.lock().unwrap() = None;
        self.loaded.store(false, Ordering::SeqCst);
        self.last_fetch.store(0, Ordering::SeqCst);
    }

    pub fn name_of(&self, uid: &str) -> String {
        if let Some(a) = self.activity.lock().unwrap().get(uid).filter(|a| !a.name.is_empty()) {
            return a.name.clone();
        }
        self.friends.lock().unwrap().iter().find(|f| f.uid == uid).map(|f| f.name.clone()).unwrap_or_else(|| "Jemand".into())
    }
}

fn new_code() -> String {
    use rand::Rng;
    let mut rng = rand::rng();
    (0..8).map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char).collect()
}

/// Eingabe → Code (Groß, ohne Bindestrich/Leerzeichen)
pub fn clean_code(input: &str) -> String {
    input.to_uppercase().chars().filter(|c| c.is_ascii_alphanumeric()).collect()
}

/// „ABCD-EFGH“
pub fn show_code(code: &str) -> String {
    if code.len() == 8 {
        format!("{}-{}", &code[..4], &code[4..])
    } else {
        code.to_string()
    }
}

/// ID der Freundschaft: beide UIDs sortiert
pub fn pair_id(a: &str, b: &str) -> String {
    if a < b {
        format!("{a}_{b}")
    } else {
        format!("{b}_{a}")
    }
}

fn request_id(from: &str, to: &str) -> String {
    format!("req_{from}_{to}")
}

/// Song für Freunde: lokale Pfade bleiben privat (die ID lokaler Songs ist der Dateipfad)
pub fn for_friend(track: &Track) -> Track {
    let mut t = track.clone();
    t.path = None;
    if t.source == "local" {
        t.id = format!("local-{}", fnv_hash(&track.id));
    }
    t
}

fn track_value(track: &Track) -> Value {
    serde_json::to_value(for_friend(track)).unwrap_or(Value::Null)
}

fn parse_track(v: &Value) -> Option<Track> {
    if !v.is_object() {
        return None;
    }
    serde_json::from_value::<Track>(v.clone()).ok().filter(|t| !t.id.is_empty())
}

fn text(v: &Value, key: &str) -> String {
    v[key].as_str().unwrap_or("").to_string()
}

fn number(v: &Value, key: &str) -> u64 {
    v[key].as_u64().or_else(|| v[key].as_f64().map(|f| f.max(0.0) as u64)).unwrap_or(0)
}

pub fn parse_message(id: &str, v: &Value) -> Message {
    let playlist = v["playlist"].is_object().then(|| {
        let tracks = v["playlist"]["tracks"].as_array().map(|a| a.iter().filter_map(parse_track).collect()).unwrap_or_default();
        (text(&v["playlist"], "name"), tracks)
    });
    Message {
        id: id.to_string(),
        kind: text(v, "kind"),
        from: text(v, "from"),
        from_name: v["fromName"].as_str().filter(|n| !n.is_empty()).unwrap_or("Jemand").to_string(),
        to: text(v, "to"),
        to_name: v["toName"].as_str().filter(|n| !n.is_empty()).unwrap_or("Jemand").to_string(),
        at: number(v, "at"),
        track: parse_track(&v["track"]),
        playlist,
        room: v["room"].as_str().filter(|r| !r.is_empty()).map(str::to_string),
        shared: v["shared"]["id"].as_str().filter(|id| !id.is_empty()).map(|id| (id.to_string(), text(&v["shared"], "name"))),
    }
}

pub fn parse_activity(v: &Value) -> Activity {
    Activity {
        name: text(v, "name"),
        seen: number(v, "seen"),
        track: parse_track(&v["track"]),
        playing: v["playing"].as_bool().unwrap_or(false),
        position: v["position"].as_f64().unwrap_or(0.0),
        at: number(v, "at"),
        room: v["room"].as_str().filter(|r| !r.is_empty()).map(str::to_string),
    }
}

/// „vor 5 Min.“
pub fn ago(ms: u64, now: u64) -> String {
    let minutes = now.saturating_sub(ms) / 60_000;
    match minutes {
        0 => "gerade eben".into(),
        1..=59 => format!("vor {minutes} Min."),
        60..=1439 => format!("vor {} Std.", minutes / 60),
        _ if minutes < 2880 => "gestern".into(),
        _ => format!("vor {} Tagen", minutes / 1440),
    }
}

fn song_text(t: &Track) -> String {
    match t.artist.as_deref().filter(|a| !a.is_empty()) {
        Some(a) => format!("{} – {a}", t.title),
        None => t.title.clone(),
    }
}

/// Zeile unter dem Namen eines Freundes
pub fn status_text(activity: Option<&Activity>, now: u64) -> String {
    let Some(a) = activity.filter(|a| now.saturating_sub(a.seen) < ONLINE_MS) else { return "Offline".into() };
    let room = if a.room.is_some() { " · Zusammen hören offen" } else { "" };
    match &a.track {
        Some(t) if a.playing => format!("Hört gerade: {}{room}", song_text(t)),
        Some(t) => format!("Pausiert: {}{room}", song_text(t)),
        None => format!("Online{room}"),
    }
}

/// Wo der Freund im Song gerade ist (Sekunden)
pub fn live_position(a: &Activity, now: u64) -> f64 {
    let elapsed = if a.playing { now.saturating_sub(a.at) as f64 / 1000.0 } else { 0.0 };
    let position = a.position + elapsed;
    let duration = a.track.as_ref().map(|t| t.duration).unwrap_or(0.0);
    if duration > 0.0 && position > duration - 5.0 {
        0.0
    } else {
        position.max(0.0)
    }
}

/// Alles zu Freunden in der Cloud löschen (beim Löschen des Kontos)
pub async fn delete_cloud_data(account: &Account, uid: &str) {
    if let Ok(Some(profile)) = account.get_doc(&format!("users/{uid}")).await {
        if let Some(code) = profile["friendCode"].as_str() {
            let _ = account.delete_doc(&format!("friendcodes/{code}")).await;
        }
    }
    let _ = account.delete_doc(&format!("activity/{uid}")).await;
    let mut writes = Vec::new();
    if let Ok(ships) = account.query("friendships", &[("members", "ARRAY_CONTAINS", json!(uid))]).await {
        writes.extend(ships.iter().map(|(id, _)| json!({ "delete": doc_name(&format!("friendships/{id}")) })));
    }
    for field in ["to", "from"] {
        if let Ok(messages) = account.query("inbox", &[(field, "EQUAL", json!(uid))]).await {
            writes.extend(messages.iter().map(|(id, _)| json!({ "delete": doc_name(&format!("inbox/{id}")) })));
        }
    }
    let _ = account.commit(writes).await;
}

// --- Seite -------------------------------------------------------------------------

pub(crate) fn action_card(id: String, title: &str) -> CardData {
    CardData { title: title.into(), subtitle: String::new(), art: None, round: false, target: Target::Action(id) }
}

/// Zeile mit Menü: Titel, Beschreibung, Knopf-Text, Einträge (Kennung, Text)
pub(crate) fn menu_row(p: &mut PageData, title: &str, subtitle: &str, button: &str, entries: Vec<(String, String)>) {
    p.rows.push(RowData {
        kind: "select",
        label: button.into(),
        text: title.into(),
        subtext: subtitle.into(),
        cards: entries.into_iter().map(|(id, label)| action_card(id, &label)).collect(),
        ..Default::default()
    });
}

pub(crate) fn button_row(p: &mut PageData, id: &str, title: &str, subtitle: &str, button: &str) {
    p.rows.push(RowData {
        kind: "setting",
        label: "button".into(),
        text: title.into(),
        subtext: subtitle.into(),
        cards: vec![action_card(id.into(), button)],
        ..Default::default()
    });
}

fn toggle_row(p: &mut PageData, id: &str, title: &str, subtitle: &str, on: bool) {
    p.rows.push(RowData {
        kind: "setting",
        label: "toggle".into(),
        text: title.into(),
        subtext: subtitle.into(),
        number: on as i32,
        cards: vec![action_card(id.into(), "")],
        ..Default::default()
    });
}

/// Menüzeile „Mit einem Freund teilen“ (Playlist-Seite); `None` ohne Freunde
pub fn share_row(app: &Arc<App>, playlist: &str) -> Option<RowData> {
    if app.account.logged_in().is_none() || !app.settings.lock().unwrap().module_on("friends") {
        return None;
    }
    let friends = app.friends.friends.lock().unwrap().clone();
    if friends.is_empty() {
        return None;
    }
    let mut p = PageData::default();
    menu_row(
        &mut p,
        "Mit Freunden teilen",
        "Schick diese Playlist an einen Freund",
        "Freund wählen",
        friends.iter().map(|f| (format!("friend:send-playlist:{}:{playlist}", f.uid), f.name.clone())).collect(),
    );
    p.rows.pop()
}

pub fn page(app: &Arc<App>) -> PageData {
    let mut p = PageData::default();
    p.title("Freunde");
    if app.account.logged_in().is_none() {
        p.message("Für Freunde brauchst du ein Wavely-Konto. Melde dich in den Einstellungen an.");
        p.buttons(&[("friend:login", "Zur Anmeldung", icon::SETTINGS)]);
        return p;
    }
    let f = &app.friends;
    let now = now_ms();
    let settings = app.settings.lock().unwrap().clone();
    let together_on = settings.module_on("together");

    match f.code.lock().unwrap().clone() {
        Some(code) => button_row(&mut p, "friend:copy", &format!("Dein Freundescode: {}", show_code(&code)), "Gib ihn an Freunde weiter – damit können sie dich hinzufügen", "Kopieren"),
        None => button_row(&mut p, "friend:refresh", "Dein Freundescode", "Wird erstellt …", "Neu laden"),
    }
    p.buttons(&[("friend:add", "Freund hinzufügen", icon::PLUS), ("friend:refresh", "Aktualisieren", icon::REFRESH)]);
    if let Some(e) = f.error.lock().unwrap().clone() {
        p.rows.push(RowData { kind: "message", text: format!("Laden fehlgeschlagen: {e}"), number: 1, ..Default::default() });
    }
    if !f.loaded.load(Ordering::SeqCst) {
        p.message("Freunde werden geladen …");
        return p;
    }

    let inbox = f.inbox.lock().unwrap().clone();
    let requests: Vec<&Message> = inbox.iter().filter(|m| m.kind == "request").collect();
    if !requests.is_empty() {
        p.heading("Anfragen");
        for r in requests {
            p.text(format!("{} möchte mit dir befreundet sein ({})", r.from_name, ago(r.at, now)));
            p.buttons(&[
                (&format!("friend:accept:{}", r.from), "Annehmen", icon::CHECK),
                (&format!("friend:decline:{}", r.from), "Ablehnen", icon::CLOSE),
                (&format!("friend:block:{}", r.from), "Blockieren", ""),
            ]);
        }
    }

    let messages: Vec<&Message> = inbox.iter().filter(|m| m.kind != "request").collect();
    if !messages.is_empty() {
        p.heading("Für dich");
        for m in messages {
            let when = ago(m.at, now);
            let delete = (format!("friend:msg-delete:{}", m.id), "Entfernen".to_string());
            match m.kind.as_str() {
                "song" => {
                    let Some(t) = &m.track else { continue };
                    menu_row(
                        &mut p,
                        &song_text(t),
                        &format!("{} hat dir einen Song geschickt · {when}", m.from_name),
                        "Öffnen",
                        vec![
                            (format!("friend:msg-play:{}", m.id), "Abspielen".into()),
                            (format!("friend:msg-next:{}", m.id), "Als Nächstes spielen".into()),
                            delete,
                        ],
                    );
                }
                "playlist" => {
                    let Some((name, tracks)) = &m.playlist else { continue };
                    let n = tracks.len();
                    menu_row(
                        &mut p,
                        &format!("Playlist „{name}“ ({n} {})", if n == 1 { "Song" } else { "Songs" }),
                        &format!("{} hat dir eine Playlist geschickt · {when}", m.from_name),
                        "Öffnen",
                        vec![
                            (format!("friend:msg-play:{}", m.id), "Abspielen".into()),
                            (format!("friend:msg-save:{}", m.id), "Als Wavely-Playlist speichern".into()),
                            delete,
                        ],
                    );
                }
                "shared" => {
                    let Some((_, name)) = &m.shared else { continue };
                    menu_row(
                        &mut p,
                        &format!("{} lädt dich zur gemeinsamen Playlist „{name}“ ein", m.from_name),
                        &format!("Ihr bearbeitet sie zusammen · {when}"),
                        "Antworten",
                        vec![
                            (format!("shared:accept:{}", m.id), "Annehmen".into()),
                            (format!("shared:decline:{}", m.id), "Ablehnen".into()),
                        ],
                    );
                }
                "invite" => {
                    menu_row(
                        &mut p,
                        &format!("{} lädt dich zum Zusammen hören ein", m.from_name),
                        &format!("Einladung · {when}"),
                        "Antworten",
                        vec![(format!("friend:msg-join:{}", m.id), "Beitreten".into()), delete],
                    );
                }
                _ => {}
            }
        }
    }

    // Punkte dieser Woche im Vergleich (points.rs)
    if let Some(session) = app.account.logged_in() {
        crate::points::ranking_section(app, &mut p, &session.uid);
    }

    p.heading("Deine Freunde");
    let friends = f.friends.lock().unwrap().clone();
    let activity = f.activity.lock().unwrap().clone();
    let current = app.state.lock().unwrap().current().cloned();
    if friends.is_empty() {
        p.message("Noch keine Freunde. Schick deinen Freundescode an Freunde oder gib ihren Code bei „Freund hinzufügen“ ein.");
    }
    // Wer gerade hört zuerst, dann wer online ist, dann nach Name
    let rank = |uid: &str| -> u8 {
        match activity.get(uid).filter(|a| now.saturating_sub(a.seen) < ONLINE_MS) {
            Some(a) if a.track.is_some() && a.playing => 0,
            Some(_) => 1,
            None => 2,
        }
    };
    let mut sorted = friends.clone();
    sorted.sort_by(|a, b| rank(&a.uid).cmp(&rank(&b.uid)).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
    for friend in &sorted {
        let a = activity.get(&friend.uid).filter(|a| now.saturating_sub(a.seen) < ONLINE_MS);
        let name = a.map(|a| a.name.clone()).filter(|n| !n.is_empty()).unwrap_or_else(|| friend.name.clone());
        let mut entries = Vec::new();
        if a.is_some_and(|a| a.room.is_some()) && together_on {
            entries.push((format!("friend:listen:{}", friend.uid), "Mithören (Zusammen hören)".to_string()));
        }
        if a.is_some_and(|a| a.track.is_some()) {
            entries.push((format!("friend:take:{}", friend.uid), "Song übernehmen (an derselben Stelle)".into()));
        }
        if together_on {
            entries.push((format!("friend:invite:{}", friend.uid), "Zum Zusammen hören einladen".into()));
        }
        if current.is_some() {
            entries.push((format!("friend:send-current:{}", friend.uid), "Meinen laufenden Song schicken".into()));
        }
        entries.push((format!("friend:remove:{}", friend.uid), "Freund entfernen".into()));
        entries.push((format!("friend:block:{}", friend.uid), "Blockieren".into()));
        menu_row(&mut p, &name, &status_text(a, now), "Aktionen", entries);
        if let Some(t) = a.and_then(|a| a.track.clone()) {
            p.tracks([t]);
        }
    }

    let outgoing = f.outgoing.lock().unwrap().clone();
    if !outgoing.is_empty() {
        p.heading("Gesendete Anfragen");
        for o in outgoing {
            button_row(&mut p, &format!("friend:withdraw:{}", o.to), &o.to_name, &format!("Wartet auf Antwort · {}", ago(o.at, now)), "Zurückziehen");
        }
    }

    p.heading("Privatsphäre");
    toggle_row(
        &mut p,
        "friend:toggle-share",
        "Zeigen, was ich höre",
        "Freunde sehen deinen Song und können ihn übernehmen",
        settings.friends_share,
    );
    toggle_row(
        &mut p,
        "friend:toggle-invisible",
        "Unsichtbar",
        "Für Freunde wirkst du offline – sie sehen weder dich noch deine Songs",
        settings.friends_invisible,
    );

    let blocked = f.blocked.lock().unwrap().clone();
    if !blocked.is_empty() {
        p.heading("Blockiert");
        for b in blocked {
            button_row(&mut p, &format!("friend:unblock:{}", b.uid), &b.name, "Kann dir keine Anfragen schicken", "Freigeben");
        }
    }
    p.spacer();
    p
}

// --- Ablauf --------------------------------------------------------------------------

impl App {
    fn friends_on(&self) -> bool {
        self.account.logged_in().is_some() && self.settings.lock().unwrap().module_on("friends")
    }

    fn friends_refresh_page(self: &Arc<Self>) {
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            a.refresh_if_showing(|p| matches!(p, PageKind::Friends | PageKind::Playlist(_)));
        });
    }

    fn friends_badge(self: &Arc<Self>) {
        let count = self.friends.inbox.lock().unwrap().len() as i32;
        self.ui(move |ui| {
            use slint::ComponentHandle;
            ui.global::<crate::Nav>().set_friends_badge(count);
        });
    }

    /// Nach der Anmeldung (aus dem Abgleich): Code sicherstellen, alles laden, Aktivität zeigen
    pub async fn friends_start(self: &Arc<Self>) {
        if !self.friends_on() {
            return;
        }
        match self.friends_ensure_code().await {
            Ok(code) => *self.friends.code.lock().unwrap() = Some(code),
            Err(e) => *self.friends.error.lock().unwrap() = Some(e),
        }
        self.friends_load().await;
        self.friends_write_activity(true).await;
    }

    /// Jede Minute aus dem Abgleich: Nachrichten holen, ab und zu die Freundesliste, Lebenszeichen
    pub async fn friends_tick(self: &Arc<Self>) {
        if !self.friends_on() {
            return;
        }
        let tick = self.friends.tick.fetch_add(1, Ordering::SeqCst) + 1;
        let waiting = !self.friends.outgoing.lock().unwrap().is_empty();
        if !self.friends.loaded.load(Ordering::SeqCst) || tick % 10 == 0 || (waiting && tick % 3 == 0) {
            // Offene eigene Anfragen: ab und zu nachsehen, ob jemand angenommen hat
            self.friends_load().await;
        } else {
            self.friends_check_inbox().await;
        }
        self.friends_write_activity(false).await;
    }

    /// Eigenen Freundescode holen bzw. anlegen (Name dort aktuell halten)
    async fn friends_ensure_code(self: &Arc<Self>) -> Result<String, String> {
        let session = self.account.logged_in().ok_or("Nicht angemeldet")?;
        let profile = self.account.get_doc(&format!("users/{}", session.uid)).await?;
        if let Some(code) = profile.as_ref().and_then(|p| p["friendCode"].as_str()).map(str::to_string) {
            if let Some(entry) = self.account.get_doc(&format!("friendcodes/{code}")).await? {
                if entry["uid"].as_str() == Some(session.uid.as_str()) {
                    if entry["name"].as_str() != Some(session.name.as_str()) {
                        self.account.set_doc(&format!("friendcodes/{code}"), &json!({ "uid": session.uid, "name": session.name }), false).await?;
                    }
                    return Ok(code);
                }
            }
        }
        let mut last = String::new();
        for _ in 0..5 {
            let code = new_code();
            let write = json!({
                "update": { "name": doc_name(&format!("friendcodes/{code}")), "fields": to_fields(&json!({ "uid": session.uid, "name": session.name })) },
                "currentDocument": { "exists": false }
            });
            match self.account.commit(vec![write]).await {
                Ok(()) => {
                    self.account.set_doc(&format!("users/{}", session.uid), &json!({ "friendCode": code }), true).await?;
                    return Ok(code);
                }
                Err(e) => last = e,
            }
        }
        Err(last)
    }

    /// Freunde, Nachrichten, eigene Anfragen und Blockierte laden
    pub async fn friends_load(self: &Arc<Self>) {
        let Some(session) = self.account.logged_in() else { return };
        let me = session.uid.clone();
        let result: Result<(), String> = async {
            let ships = self.account.query("friendships", &[("members", "ARRAY_CONTAINS", json!(me))]).await?;
            let mut friends: Vec<Friend> = ships
                .iter()
                .filter_map(|(_, d)| {
                    let other = d["members"].as_array()?.iter().filter_map(|m| m.as_str()).find(|m| *m != me)?.to_string();
                    let name = d["names"][other.as_str()].as_str().unwrap_or("Jemand").to_string();
                    Some(Friend { uid: other, name })
                })
                .collect();
            friends.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
            friends.dedup_by(|a, b| a.uid == b.uid);
            let outgoing: Vec<Message> = self
                .account
                .query("inbox", &[("from", "EQUAL", json!(me)), ("kind", "EQUAL", json!("request"))])
                .await?
                .iter()
                .map(|(id, d)| parse_message(id, d))
                // Schon befreundet (die andere Seite hat angenommen, Anfrage blieb liegen)
                .filter(|m| !friends.iter().any(|f| f.uid == m.to))
                .collect();
            let blocked: Vec<Friend> = self
                .account
                .list_docs(&format!("users/{me}/blocks"))
                .await?
                .iter()
                .map(|d| Friend { uid: text(d, "uid"), name: d["name"].as_str().unwrap_or("Jemand").to_string() })
                .filter(|f| !f.uid.is_empty())
                .collect();
            *self.friends.friends.lock().unwrap() = friends;
            *self.friends.outgoing.lock().unwrap() = outgoing;
            *self.friends.blocked.lock().unwrap() = blocked;
            Ok(())
        }
        .await;
        *self.friends.error.lock().unwrap() = result.err();
        self.friends.loaded.store(true, Ordering::SeqCst);
        self.friends_check_inbox().await;
        if self.current_page().is_some_and(|p| matches!(p, PageKind::Friends)) {
            self.friends_fetch_activity().await;
        }
        self.friends_refresh_page();
    }

    /// Nachrichten an mich holen; Neues kurz melden
    async fn friends_check_inbox(self: &Arc<Self>) {
        let Some(session) = self.account.logged_in() else { return };
        let Ok(found) = self.account.query("inbox", &[("to", "EQUAL", json!(session.uid))]).await else { return };
        let now = now_ms();
        let blocked: HashSet<String> = self.friends.blocked.lock().unwrap().iter().map(|b| b.uid.clone()).collect();
        let mut messages = Vec::new();
        for (id, d) in &found {
            let m = parse_message(id, d);
            // Alte Einladungen und Nachrichten von Blockierten wegräumen
            if (m.kind == "invite" && now.saturating_sub(m.at) > INVITE_MAX_AGE) || blocked.contains(&m.from) {
                let _ = self.account.delete_doc(&format!("inbox/{id}")).await;
                continue;
            }
            messages.push(m);
        }
        // Spamschutz: zu viele Songs/Einladungen kurz hintereinander vom selben Absender still löschen
        let keys: Vec<(String, String, String, u64)> = messages.iter().map(|m| (m.id.clone(), m.from.clone(), m.kind.clone(), m.at)).collect();
        let spam = crate::spam::filter_incoming(&keys);
        if !spam.is_empty() {
            messages.retain(|m| !spam.contains(&m.id));
            for id in &spam {
                let _ = self.account.delete_doc(&format!("inbox/{id}")).await;
            }
        }
        messages.sort_by(|a, b| b.at.cmp(&a.at));
        let fresh: Vec<Message> = {
            let mut known = self.friends.known.lock().unwrap();
            let fresh = match known.as_ref() {
                Some(k) => messages.iter().filter(|m| !k.contains(&m.id)).cloned().collect(),
                None => Vec::new(),
            };
            *known = Some(messages.iter().map(|m| m.id.clone()).collect());
            fresh
        };
        let changed = format!("{:?}", *self.friends.inbox.lock().unwrap()) != format!("{messages:?}");
        *self.friends.inbox.lock().unwrap() = messages;
        if let Some(m) = fresh.first() {
            let text = match m.kind.as_str() {
                "request" => format!("{} möchte mit dir befreundet sein – unter „Freunde“", m.from_name),
                "song" => format!("{} hat dir einen Song geschickt – unter „Freunde“", m.from_name),
                "playlist" => format!("{} hat dir eine Playlist geschickt – unter „Freunde“", m.from_name),
                "invite" => format!("{} lädt dich zum Zusammen hören ein – unter „Freunde“", m.from_name),
                "shared" => format!("{} lädt dich zu einer gemeinsamen Playlist ein – unter „Freunde“", m.from_name),
                _ => String::new(),
            };
            if !text.is_empty() {
                self.toast(&text, false);
            }
        }
        // Neue Freundschaft durch eine Anfrage von mir? Dann ist die Liste beim nächsten Laden neu.
        self.friends_badge();
        if changed {
            self.friends_refresh_page();
        }
    }

    /// Aktivität aller Freunde holen
    async fn friends_fetch_activity(self: &Arc<Self>) {
        let friends = self.friends.friends.lock().unwrap().clone();
        self.friends.last_fetch.store(now_ms(), Ordering::SeqCst);
        if friends.is_empty() {
            return;
        }
        let paths: Vec<String> = friends.iter().map(|f| format!("activity/{}", f.uid)).collect();
        let found = match self.account.batch_get(&paths).await {
            Ok(found) => found,
            // Z. B. hat jemand die Freundschaft gerade beendet: dann einzeln (der Rest geht)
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
        let map: HashMap<String, Activity> = found
            .into_iter()
            .filter_map(|(path, doc)| Some((path.strip_prefix("activity/")?.to_string(), parse_activity(&doc?))))
            .collect();
        let fingerprint = |m: &HashMap<String, Activity>| {
            let mut v: Vec<_> = m.iter().map(|(k, a)| format!("{k}{a:?}")).collect();
            v.sort();
            v
        };
        let changed = fingerprint(&self.friends.activity.lock().unwrap()) != fingerprint(&map);
        *self.friends.activity.lock().unwrap() = map;
        if changed {
            self.friends_refresh_page();
        }
        // Rangliste: Punkte der Freunde (seltener)
        self.points_fetch_friends().await;
    }

    /// Freunde-Seite wird angezeigt: Aktivität holen und alle 30 Sekunden auffrischen, solange sie offen ist
    pub fn friends_page_shown(self: &Arc<Self>) {
        if !self.friends_on() || self.friends.polling.swap(true, Ordering::SeqCst) {
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            loop {
                if !app.friends_on() || !app.current_page().is_some_and(|p| matches!(p, PageKind::Friends)) {
                    break;
                }
                if !app.friends.loaded.load(Ordering::SeqCst) {
                    app.friends_start().await;
                }
                if now_ms().saturating_sub(app.friends.last_fetch.load(Ordering::SeqCst)) >= (POLL_SECS - 5) * 1000 {
                    app.friends_fetch_activity().await;
                }
                // In kurzen Schritten warten, damit die Schleife nach dem Verlassen bald endet
                for _ in 0..POLL_SECS / 2 {
                    tokio::time::sleep(std::time::Duration::from_secs(2)).await;
                    if !app.current_page().is_some_and(|p| matches!(p, PageKind::Friends)) {
                        break;
                    }
                }
            }
            app.friends.polling.store(false, Ordering::SeqCst);
        });
    }

    /// Song gewechselt, Play/Pause, gesprungen: eigene Aktivität (kurz verzögert, damit schnelles
    /// Weiterschalten nur einmal schreibt)
    pub fn share_activity(self: &Arc<Self>) {
        // Automatische Tests sollen nichts ins Konto schreiben
        if std::env::var_os("WAVELY_TEST_STEPS").is_some() || std::env::var_os("WAVELY_TEST_PLAY").is_some() {
            return;
        }
        if self.account.logged_in().is_none() {
            return;
        }
        let token = self.friends.share_token.fetch_add(1, Ordering::SeqCst) + 1;
        let app = self.clone();
        self.rt.spawn(async move {
            tokio::time::sleep(std::time::Duration::from_secs(3)).await;
            if app.friends.share_token.load(Ordering::SeqCst) == token {
                app.friends_write_activity(false).await;
            }
        });
    }

    /// Eigene Aktivität schreiben, wenn sich etwas geändert hat (oder fürs Lebenszeichen)
    pub(crate) async fn friends_write_activity(self: &Arc<Self>, force: bool) {
        if std::env::var_os("WAVELY_TEST_STEPS").is_some() || std::env::var_os("WAVELY_TEST_PLAY").is_some() {
            return;
        }
        let Some(session) = self.account.logged_in() else { return };
        let (visible, share) = {
            let s = self.settings.lock().unwrap();
            (s.module_on("friends") && !s.friends_invisible, s.friends_share)
        };
        let path = format!("activity/{}", session.uid);
        // Ohne Freunde liest es niemand – dann gar nicht erst schreiben
        if visible && self.friends.friends.lock().unwrap().is_empty() {
            return;
        }
        if !visible {
            let hidden = self.friends.shared.lock().unwrap().as_ref().is_some_and(|s| s.key == "hidden");
            if !hidden || force {
                if self.account.commit(vec![json!({ "delete": doc_name(&path) })]).await.is_ok() {
                    *self.friends.shared.lock().unwrap() = Some(Shared { key: "hidden".into(), at: now_ms(), position: 0.0, playing: false });
                }
            }
            return;
        }
        let (track, playing, position) = {
            let s = self.state.lock().unwrap();
            (s.current().cloned(), s.playing, s.position)
        };
        let room = if share {
            self.room.lock().unwrap().as_ref().filter(|r| r.role == "host").map(|r| r.code.clone())
        } else {
            None
        };
        let track = if share { track } else { None };
        let key = format!(
            "{}|{playing}|{}|{}",
            track.as_ref().map(|t| format!("{}:{}", t.source, t.id)).unwrap_or_default(),
            room.clone().unwrap_or_default(),
            session.name
        );
        let now = now_ms();
        if let Some(last) = self.friends.shared.lock().unwrap().clone() {
            if !force && last.key == key && now.saturating_sub(last.at) < HEARTBEAT_MS {
                // Nur bei größeren Sprüngen im laufenden Song neu schreiben
                let expected = last.position + if last.playing { now.saturating_sub(last.at) as f64 / 1000.0 } else { 0.0 };
                if !playing || (expected - position).abs() < 15.0 {
                    return;
                }
            }
        }
        let doc = json!({
            "name": session.name,
            "seen": now,
            "track": track.as_ref().map(track_value).unwrap_or(Value::Null),
            "playing": playing && track.is_some(),
            "position": position,
            "at": now,
            "room": room.map(Value::from).unwrap_or(Value::Null),
        });
        if self.account.set_doc(&path, &doc, false).await.is_ok() {
            *self.friends.shared.lock().unwrap() = Some(Shared { key, at: now, position, playing });
        }
    }

    /// Sofort schreiben (z. B. nach Ändern der Privatsphäre)
    pub async fn friends_write_activity_now(self: &Arc<Self>) {
        self.friends_write_activity(true).await;
    }

    /// Beim Beenden: für Freunde offline gehen
    pub async fn friends_offline(self: &Arc<Self>) {
        let Some(session) = self.account.logged_in() else { return };
        let shown = self.friends.shared.lock().unwrap().as_ref().is_some_and(|s| s.key != "hidden");
        if shown {
            let _ = self.account.delete_doc(&format!("activity/{}", session.uid)).await;
        }
    }

    /// Beim Abmelden: offline gehen und alles vergessen
    pub fn friends_logout(self: &Arc<Self>) {
        let session = self.account.logged_in();
        let shown = self.friends.shared.lock().unwrap().as_ref().is_some_and(|s| s.key != "hidden");
        self.friends.reset();
        self.friends_badge();
        if let (Some(session), true) = (session, shown) {
            let app = self.clone();
            // Das Anmelde-Token bleibt noch eine Weile gültig
            self.rt.spawn(async move {
                let _ = app.account.delete_doc(&format!("activity/{}", session.uid)).await;
            });
        }
    }

    // --- Aktionen ----------------------------------------------------------------------

    /// Knöpfe und Menüs der Freunde-Seite ("friend:…" ohne Präfix)
    pub fn friend_action(self: &Arc<Self>, action: &str) {
        let (verb, arg) = action.split_once(':').unwrap_or((action, ""));
        let arg = arg.to_string();
        match verb {
            "login" => {
                *self.settings_tab.lock().unwrap() = "account".into();
                self.ui(|ui| {
                    use slint::ComponentHandle;
                    ui.global::<crate::SettingsTabs>().set_current("account".into());
                });
                self.show_view("settings");
            }
            "add" => {
                *self.dialog_target.lock().unwrap() = Some("friend-add".into());
                self.ui(|ui| {
                    use slint::ComponentHandle;
                    let d = ui.global::<crate::Dialog>();
                    d.set_title("Freundescode eingeben".into());
                    d.set_value(Default::default());
                    d.set_confirm_text("Anfrage schicken".into());
                    d.set_open(true);
                });
            }
            "copy" => {
                if let Some(code) = self.friends.code.lock().unwrap().clone() {
                    crate::host::copy_text(&show_code(&code));
                    self.toast("Freundescode kopiert", false);
                }
            }
            "refresh" => {
                let app = self.clone();
                self.rt.spawn(async move {
                    app.friends_start().await;
                    app.friends_fetch_activity().await;
                });
            }
            "toggle-share" | "toggle-invisible" => {
                {
                    let mut s = self.settings.lock().unwrap();
                    if verb == "toggle-share" {
                        s.friends_share = !s.friends_share;
                    } else {
                        s.friends_invisible = !s.friends_invisible;
                    }
                }
                self.save_settings();
                let app = self.clone();
                self.rt.spawn(async move { app.friends_write_activity(true).await });
                self.friends_refresh_page();
                self.settings_changed();
            }
            "accept" => self.friend_accept(arg),
            "decline" => self.friend_spawn(move |app: Arc<App>, me: String| async move {
                app.account.commit(vec![json!({ "delete": doc_name(&format!("inbox/{}", request_id(&arg, &me))) })]).await?;
                app.friends.inbox.lock().unwrap().retain(|m| !(m.kind == "request" && m.from == arg));
                Ok("Anfrage abgelehnt".into())
            }),
            "withdraw" => self.friend_spawn(move |app: Arc<App>, me: String| async move {
                app.account.commit(vec![json!({ "delete": doc_name(&format!("inbox/{}", request_id(&me, &arg))) })]).await?;
                app.friends.outgoing.lock().unwrap().retain(|m| m.to != arg);
                Ok("Anfrage zurückgezogen".into())
            }),
            "remove" => self.friend_spawn(move |app: Arc<App>, me: String| async move {
                let name = app.friends.name_of(&arg);
                app.account.commit(vec![json!({ "delete": doc_name(&format!("friendships/{}", pair_id(&me, &arg))) })]).await?;
                app.friends.friends.lock().unwrap().retain(|f| f.uid != arg);
                app.friends.activity.lock().unwrap().remove(&arg);
                Ok(format!("{name} ist nicht mehr in deiner Freundesliste"))
            }),
            "block" => self.friend_spawn(move |app: Arc<App>, me: String| async move {
                let name = {
                    let inbox = app.friends.inbox.lock().unwrap();
                    inbox.iter().find(|m| m.from == arg).map(|m| m.from_name.clone())
                }
                .unwrap_or_else(|| app.friends.name_of(&arg));
                app.account
                    .set_doc(&format!("users/{me}/blocks/{arg}"), &json!({ "uid": arg, "name": name, "at": now_ms() }), false)
                    .await?;
                // Freundschaft, Anfragen und Nachrichten dieser Person entfernen (was es nicht gibt, schlägt still fehl)
                let _ = app.account.delete_doc(&format!("friendships/{}", pair_id(&me, &arg))).await;
                let _ = app.account.delete_doc(&format!("inbox/{}", request_id(&me, &arg))).await;
                let ids: Vec<String> = app.friends.inbox.lock().unwrap().iter().filter(|m| m.from == arg).map(|m| m.id.clone()).collect();
                for id in ids {
                    let _ = app.account.delete_doc(&format!("inbox/{id}")).await;
                }
                app.friends.inbox.lock().unwrap().retain(|m| m.from != arg);
                app.friends.outgoing.lock().unwrap().retain(|m| m.to != arg);
                app.friends.friends.lock().unwrap().retain(|f| f.uid != arg);
                app.friends.activity.lock().unwrap().remove(&arg);
                app.friends.blocked.lock().unwrap().push(Friend { uid: arg.clone(), name: name.clone() });
                Ok(format!("{name} ist blockiert"))
            }),
            "unblock" => self.friend_spawn(move |app: Arc<App>, me: String| async move {
                app.account.commit(vec![json!({ "delete": doc_name(&format!("users/{me}/blocks/{arg}")) })]).await?;
                app.friends.blocked.lock().unwrap().retain(|b| b.uid != arg);
                Ok("Blockierung aufgehoben".into())
            }),
            "listen" => {
                let room = self.friends.activity.lock().unwrap().get(&arg).and_then(|a| a.room.clone());
                match room {
                    Some(code) => self.together_join(code),
                    None => self.friend_take(&arg),
                }
            }
            "take" => self.friend_take(&arg),
            "invite" => self.friend_invite(arg),
            "send-current" => {
                let track = self.state.lock().unwrap().current().cloned();
                if let Some(track) = track {
                    self.friend_send_track(&arg, track);
                }
            }
            "send-playlist" => {
                // "{uid}:{playlist}"
                let Some((uid, playlist)) = arg.split_once(':') else { return };
                self.friend_send_playlist(uid, playlist);
            }
            "msg-play" | "msg-next" | "msg-save" | "msg-join" | "msg-delete" => self.friend_message_action(verb, &arg),
            _ => {}
        }
    }

    /// Aufgabe im Hintergrund; danach Meldung und Seite neu
    pub(crate) fn friend_spawn<F, Fut>(self: &Arc<Self>, task: F)
    where
        F: FnOnce(Arc<App>, String) -> Fut + Send + 'static,
        Fut: std::future::Future<Output = Result<String, String>> + Send + 'static,
    {
        let Some(session) = self.account.logged_in() else {
            self.toast("Bitte zuerst im Wavely-Konto anmelden (Einstellungen).", true);
            return;
        };
        let app = self.clone();
        self.rt.spawn(async move {
            match task(app.clone(), session.uid).await {
                Ok(text) => app.toast(&text, false),
                Err(e) if e.starts_with("Nicht so schnell") => app.toast(&e, true),
                Err(e) => app.toast(&format!("Das hat nicht geklappt: {e}"), true),
            }
            app.friends_badge();
            app.friends_refresh_page();
        });
    }

    /// Freundescode eingegeben (Dialog)
    pub fn friend_add(self: &Arc<Self>, input: String) {
        let code = clean_code(&input);
        if code.len() != 8 {
            self.toast("Ein Freundescode hat 8 Zeichen, z. B. ABCD-EFGH.", true);
            return;
        }
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            if app.friends.code.lock().unwrap().as_deref() == Some(code.as_str()) {
                return Err("Das ist dein eigener Code.".into());
            }
            let entry = app.account.get_doc(&format!("friendcodes/{code}")).await?.ok_or("Zu diesem Code gibt es niemanden.")?;
            let uid = text(&entry, "uid");
            let name = entry["name"].as_str().filter(|n| !n.is_empty()).unwrap_or("Jemand").to_string();
            if uid.is_empty() || uid == me {
                return Err("Das ist dein eigener Code.".into());
            }
            if app.friends.friends.lock().unwrap().iter().any(|f| f.uid == uid) {
                return Ok(format!("Du bist schon mit {name} befreundet"));
            }
            if app.friends.blocked.lock().unwrap().iter().any(|b| b.uid == uid) {
                return Err(format!("Du hast {name} blockiert. Gib die Person unten bei „Blockiert“ zuerst frei."));
            }
            // Hat die Person mich schon angefragt? Dann gleich annehmen.
            let theirs = app.friends.inbox.lock().unwrap().iter().any(|m| m.kind == "request" && m.from == uid);
            if theirs {
                app.friend_accept_now(&me, &uid).await?;
                return Ok(format!("Du bist jetzt mit {name} befreundet"));
            }
            if app.friends.outgoing.lock().unwrap().iter().any(|m| m.to == uid) {
                return Ok(format!("Deine Anfrage an {name} ist schon unterwegs"));
            }
            let my_name = app.account.logged_in().map(|s| s.name).unwrap_or_default();
            let now = now_ms();
            let id = request_id(&me, &uid);
            let data = json!({ "kind": "request", "from": me, "fromName": my_name, "to": uid, "toName": name, "at": now });
            let write = json!({ "update": { "name": doc_name(&format!("inbox/{id}")), "fields": to_fields(&data) }, "currentDocument": { "exists": false } });
            app.account.commit(vec![write]).await.map_err(|e| {
                if e.contains("verweigert") { "Die Anfrage wurde nicht angenommen.".to_string() } else { e }
            })?;
            app.friends.outgoing.lock().unwrap().push(parse_message(&id, &data));
            Ok(format!("Anfrage an {name} geschickt"))
        });
    }

    fn friend_accept(self: &Arc<Self>, uid: String) {
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            app.friend_accept_now(&me, &uid).await?;
            Ok(format!("Du bist jetzt mit {} befreundet", app.friends.name_of(&uid)))
        });
    }

    /// Anfrage von `uid` annehmen: Freundschaft anlegen und Anfrage löschen (in einem Schritt)
    async fn friend_accept_now(self: &Arc<Self>, me: &str, uid: &str) -> Result<(), String> {
        let their_name = {
            let inbox = self.friends.inbox.lock().unwrap();
            inbox.iter().find(|m| m.kind == "request" && m.from == uid).map(|m| m.from_name.clone()).unwrap_or_else(|| "Jemand".into())
        };
        let my_name = self.account.logged_in().map(|s| s.name).unwrap_or_default();
        let mut members = [me.to_string(), uid.to_string()];
        members.sort();
        let mut names = serde_json::Map::new();
        names.insert(me.to_string(), json!(my_name));
        names.insert(uid.to_string(), json!(their_name));
        let data = json!({ "members": members, "names": names, "since": now_ms() });
        self.account
            .commit(vec![
                json!({ "update": { "name": doc_name(&format!("friendships/{}", pair_id(me, uid))), "fields": to_fields(&data) }, "currentDocument": { "exists": false } }),
                json!({ "delete": doc_name(&format!("inbox/{}", request_id(uid, me))) }),
            ])
            .await?;
        // Eigene Anfrage an dieselbe Person (beide gleichzeitig) aufräumen
        let mine = self.friends.outgoing.lock().unwrap().iter().any(|m| m.to == uid);
        if mine {
            let _ = self.account.delete_doc(&format!("inbox/{}", request_id(me, uid))).await;
            self.friends.outgoing.lock().unwrap().retain(|m| m.to != uid);
        }
        self.friends.inbox.lock().unwrap().retain(|m| !(m.kind == "request" && m.from == uid));
        let mut friends = self.friends.friends.lock().unwrap();
        if !friends.iter().any(|f| f.uid == uid) {
            friends.push(Friend { uid: uid.to_string(), name: their_name });
        }
        Ok(())
    }

    /// Nachricht an einen Freund schreiben
    pub(crate) async fn friend_send(self: &Arc<Self>, me: &str, to: &str, kind: &str, extra: Value) -> Result<(), String> {
        self.friend_send_allowed(to, kind)?;
        let my_name = self.account.logged_in().map(|s| s.name).unwrap_or_default();
        let mut data = json!({ "kind": kind, "from": me, "fromName": my_name, "to": to, "at": now_ms() });
        if let (Some(obj), Some(more)) = (data.as_object_mut(), extra.as_object()) {
            obj.extend(more.clone());
        }
        let id = crate::playlists::new_id();
        self.account
            .commit(vec![json!({ "update": { "name": doc_name(&format!("inbox/{id}")), "fields": to_fields(&data) }, "currentDocument": { "exists": false } })])
            .await?;
        self.friends.limiter.lock().unwrap().record(to, kind, now_ms());
        Ok(())
    }

    /// Spamschutz vor dem Senden: Fehlertext, wenn an `to` gerade zu viel ging
    pub(crate) fn friend_send_allowed(&self, to: &str, kind: &str) -> Result<(), String> {
        let check = self.friends.limiter.lock().unwrap().check(to, kind, now_ms());
        check.map_err(|wait| {
            let what = if kind == "invite" || kind == "shared" { "die nächste Einladung" } else { "wieder etwas" };
            format!(
                "Nicht so schnell – an {} kannst du {what} in {} schicken.",
                self.friends.name_of(to),
                crate::spam::wait_text(wait)
            )
        })
    }

    pub fn friend_send_track(self: &Arc<Self>, uid: &str, track: Track) {
        let uid = uid.to_string();
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            app.friend_send(&me, &uid, "song", json!({ "track": track_value(&track) })).await?;
            // Wochen-Challenge „Schick einem Freund einen Song“ (nur erfolgreich verschickte)
            let song = crate::points::song_id(&track).unwrap_or_else(|| format!("{}:{}", track.source, track.id));
            app.challenge_events(&[(crate::challenges::Kind::Share, format!("{uid}|{song}"))]);
            Ok(format!("„{}“ an {} geschickt", track.title, app.friends.name_of(&uid)))
        });
    }

    pub fn friend_send_playlist(self: &Arc<Self>, uid: &str, playlist: &str) {
        let Some((name, tracks)) = self.playlists.lock().unwrap().get(playlist).map(|p| (p.name.clone(), p.items.iter().map(|i| i.track.clone()).collect::<Vec<_>>())) else {
            return;
        };
        if tracks.is_empty() {
            self.toast("Die Playlist ist noch leer.", true);
            return;
        }
        let uid = uid.to_string();
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            let cut = tracks.len() > MAX_PLAYLIST;
            let list: Vec<Value> = tracks.iter().take(MAX_PLAYLIST).map(track_value).collect();
            app.friend_send(&me, &uid, "playlist", json!({ "playlist": { "name": name, "tracks": list } })).await?;
            app.challenge_events(&[(crate::challenges::Kind::Share, format!("{uid}|playlist:{}", fnv_hash(&name)))]);
            let who = app.friends.name_of(&uid);
            Ok(if cut { format!("„{name}“ an {who} geschickt (die ersten {MAX_PLAYLIST} Songs)") } else { format!("„{name}“ an {who} geschickt") })
        });
    }

    /// Zum Zusammen hören einladen (öffnet bei Bedarf einen Raum)
    fn friend_invite(self: &Arc<Self>, uid: String) {
        if self.room.lock().unwrap().as_ref().is_some_and(|r| r.role != "host") {
            self.toast("Du hörst gerade bei jemand anderem mit. Verlass den Raum zuerst.", true);
            return;
        }
        // Spamschutz vor dem Öffnen des Raums prüfen
        if let Err(e) = self.friend_send_allowed(&uid, "invite") {
            self.toast(&e, true);
            return;
        }
        if self.room.lock().unwrap().is_none() {
            self.together_start();
        }
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            // Warten, bis der Raum offen ist
            let mut code = None;
            for _ in 0..30 {
                code = app.room.lock().unwrap().as_ref().filter(|r| r.role == "host").map(|r| r.code.clone());
                if code.is_some() {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(200)).await;
            }
            let code = code.ok_or("Der Raum konnte nicht geöffnet werden.")?;
            app.friend_send(&me, &uid, "invite", json!({ "room": code })).await?;
            // Freunde sehen den Raum auch in der Aktivität
            app.share_activity();
            Ok(format!("Einladung an {} geschickt", app.friends.name_of(&uid)))
        });
    }

    /// Song eines Freundes übernehmen, an der Stelle, an der er gerade ist
    fn friend_take(self: &Arc<Self>, uid: &str) {
        let Some(activity) = self.friends.activity.lock().unwrap().get(uid).cloned() else { return };
        let Some(track) = activity.track.clone() else { return };
        let position = live_position(&activity, now_ms());
        self.play_shared(track, position);
    }

    /// Geteilten Song abspielen: lokale Songs anderer gibt es hier nicht – dann über YouTube
    pub fn play_shared(self: &Arc<Self>, track: Track, position: f64) {
        let app = self.clone();
        self.rt.spawn(async move {
            let track = match app.playable(track).await {
                Ok(t) => t,
                Err(e) => return app.toast(&format!("Song nicht gefunden: {e}"), true),
            };
            let _ = slint::invoke_from_event_loop(move || {
                app.play_list(vec![track], 0);
                if position > 5.0 {
                    let a = app.clone();
                    slint::Timer::single_shot(std::time::Duration::from_secs(2), move || a.seek(position + 2.0));
                }
            });
        });
    }

    async fn playable(self: &Arc<Self>, track: Track) -> Result<Track, String> {
        if track.source != "local" || track.path.is_some() {
            return Ok(track);
        }
        let video = self.resolve_video(&track).await?;
        Ok(Track { source: "youtube".into(), id: video, url: None, path: None, ..track })
    }

    async fn playable_all(self: &Arc<Self>, tracks: Vec<Track>) -> Vec<Track> {
        let mut out = Vec::new();
        for t in tracks {
            if let Ok(t) = self.playable(t).await {
                out.push(t);
            }
        }
        out
    }

    /// Nachricht erledigt: hier und in der Cloud entfernen
    pub(crate) fn friend_forget_message(self: &Arc<Self>, id: &str) {
        self.friends.inbox.lock().unwrap().retain(|m| m.id != id);
        if let Some(known) = self.friends.known.lock().unwrap().as_mut() {
            known.remove(id);
        }
        self.friends_badge();
        self.friends_refresh_page();
        let app = self.clone();
        let id = id.to_string();
        self.rt.spawn(async move {
            let _ = app.account.delete_doc(&format!("inbox/{id}")).await;
        });
    }

    fn friend_message_action(self: &Arc<Self>, verb: &str, id: &str) {
        let Some(message) = self.friends.inbox.lock().unwrap().iter().find(|m| m.id == id).cloned() else { return };
        match verb {
            "msg-play" => {
                if let Some(track) = message.track.clone() {
                    self.play_shared(track, 0.0);
                } else if let Some((_, tracks)) = message.playlist.clone() {
                    let app = self.clone();
                    self.rt.spawn(async move {
                        let tracks = app.playable_all(tracks).await;
                        if !tracks.is_empty() {
                            let _ = slint::invoke_from_event_loop(move || app.play_list(tracks, 0));
                        }
                    });
                }
            }
            "msg-next" => {
                if let Some(track) = message.track.clone() {
                    let app = self.clone();
                    self.rt.spawn(async move {
                        match app.playable(track).await {
                            Ok(t) => {
                                let _ = slint::invoke_from_event_loop(move || app.play_next(t));
                            }
                            Err(e) => app.toast(&format!("Song nicht gefunden: {e}"), true),
                        }
                    });
                }
            }
            "msg-save" => {
                if let Some((name, tracks)) = message.playlist.clone() {
                    let app = self.clone();
                    let from = message.from_name.clone();
                    self.rt.spawn(async move {
                        let tracks = app.playable_all(tracks).await;
                        let _ = slint::invoke_from_event_loop(move || {
                            let id = app.playlist_create(&format!("{name} (von {from})"), tracks);
                            app.toast("Als Wavely-Playlist gespeichert", false);
                            app.friend_forget_message(&message.id);
                            app.open(PageKind::Playlist(id));
                        });
                    });
                }
            }
            "msg-join" => {
                if let Some(code) = message.room.clone() {
                    self.together_join(code);
                }
                self.friend_forget_message(&message.id);
            }
            "msg-delete" => self.friend_forget_message(&message.id),
            _ => {}
        }
    }
}

/// Nur für automatische Tests (WAVELY_TEST_STEPS „friends-demo“): Beispieldaten zeigen, ohne
/// Konto und ohne Firebase (nichts wird gespeichert)
pub fn demo(app: &Arc<App>) {
    demo_data(app);
    app.show_view("friends");
}

/// Beispiel-Freunde, -Aktivität und -Nachrichten (auch für die Demo gemeinsamer Playlists)
pub fn demo_data(app: &Arc<App>) {
    let now = now_ms();
    let song = |id: &str, title: &str, artist: &str| Track {
        source: "youtube".into(),
        id: id.into(),
        title: title.into(),
        artist: Some(artist.into()),
        duration: 215.0,
        ..Default::default()
    };
    *app.account.session.lock().unwrap() = Some(crate::account::Session { uid: "me".into(), name: "Test".into(), ..Default::default() });
    let f = &app.friends;
    *f.code.lock().unwrap() = Some("ABCDEFGH".into());
    *f.friends.lock().unwrap() = vec![
        Friend { uid: "lea".into(), name: "Lea".into() },
        Friend { uid: "max".into(), name: "Max".into() },
        Friend { uid: "tom".into(), name: "Tom".into() },
    ];
    let mut activity = HashMap::new();
    activity.insert(
        "lea".to_string(),
        Activity { name: "Lea".into(), seen: now, track: Some(song("dQw4w9WgXcQ", "Never Gonna Give You Up", "Rick Astley")), playing: true, position: 40.0, at: now, room: Some("ABC234".into()) },
    );
    activity.insert("max".to_string(), Activity { name: "Max".into(), seen: now - 60_000, track: Some(song("kJQP7kiw5Fk", "Despacito", "Luis Fonsi")), playing: false, position: 10.0, at: now, room: None });
    *f.activity.lock().unwrap() = activity;
    let message = |id: &str, kind: &str, from: &str, name: &str| Message {
        id: id.into(),
        kind: kind.into(),
        from: from.into(),
        from_name: name.into(),
        to: "me".into(),
        to_name: String::new(),
        at: now - 300_000,
        track: None,
        playlist: None,
        room: None,
        shared: None,
    };
    let mut song_msg = message("m1", "song", "lea", "Lea");
    song_msg.track = Some(song("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen"));
    let mut list_msg = message("m2", "playlist", "max", "Max");
    list_msg.playlist = Some(("Sommer".into(), vec![song("a", "Eins", "A"), song("b", "Zwei", "B")]));
    let mut invite = message("m3", "invite", "lea", "Lea");
    invite.room = Some("ABC234".into());
    let mut shared = message("m4", "shared", "tom", "Tom");
    shared.shared = Some(("tom-list".into(), "Partyhits".into()));
    *f.inbox.lock().unwrap() = vec![message("req_jana_me", "request", "jana", "Jana"), song_msg, list_msg, invite, shared];
    let mut out = message("req_me_paul", "request", "me", "Test");
    out.to = "paul".into();
    out.to_name = "Paul".into();
    *f.outgoing.lock().unwrap() = vec![out];
    *f.blocked.lock().unwrap() = vec![Friend { uid: "spam".into(), name: "Spam-Konto".into() }];
    f.loaded.store(true, Ordering::SeqCst);
    f.last_fetch.store(now + 3_600_000, Ordering::SeqCst);
    app.friends_badge();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn codes() {
        assert_eq!(clean_code(" abcd-efgh "), "ABCDEFGH");
        assert_eq!(show_code("ABCDEFGH"), "ABCD-EFGH");
        let c = new_code();
        assert_eq!(c.len(), 8);
        assert!(c.bytes().all(|b| ALPHABET.contains(&b)));
    }

    #[test]
    fn pair_is_sorted() {
        assert_eq!(pair_id("b", "a"), "a_b");
        assert_eq!(pair_id("a", "b"), "a_b");
    }

    #[test]
    fn local_tracks_stay_private() {
        let t = Track { source: "local".into(), id: "C:\\Musik\\lied.mp3".into(), path: Some("C:\\Musik\\lied.mp3".into()), title: "Lied".into(), ..Default::default() };
        let f = for_friend(&t);
        assert!(f.path.is_none());
        assert!(!f.id.contains("Musik"));
        let v = track_value(&t);
        assert!(!v.to_string().contains("Musik"));
    }

    #[test]
    fn status_and_position() {
        let now = 10_000_000;
        assert_eq!(status_text(None, now), "Offline");
        let mut a = Activity { name: "Lea".into(), seen: now - 1000, ..Default::default() };
        assert_eq!(status_text(Some(&a), now), "Online");
        a.track = Some(Track { id: "x".into(), title: "Song".into(), artist: Some("Band".into()), duration: 200.0, ..Default::default() });
        a.playing = true;
        a.position = 10.0;
        a.at = now - 20_000;
        assert_eq!(status_text(Some(&a), now), "Hört gerade: Song – Band");
        assert!((live_position(&a, now) - 30.0).abs() < 0.01);
        a.seen = now - ONLINE_MS - 1;
        assert_eq!(status_text(Some(&a), now), "Offline");
        // Kurz vor Schluss: von vorn
        a.position = 199.0;
        assert_eq!(live_position(&a, now), 0.0);
    }

    #[test]
    fn messages_parse() {
        let v = json!({ "kind": "playlist", "from": "a", "fromName": "Lea", "to": "b", "at": 5,
            "playlist": { "name": "Mix", "tracks": [{ "source": "youtube", "id": "v1", "title": "T", "duration": 3 }] } });
        let m = parse_message("id1", &v);
        assert_eq!(m.kind, "playlist");
        let (name, tracks) = m.playlist.unwrap();
        assert_eq!(name, "Mix");
        assert_eq!(tracks.len(), 1);
        assert_eq!(ago(0, 90_000), "vor 1 Min.");
    }
}
