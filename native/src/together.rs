//! Zusammen hören über die Firebase Realtime Database mit Live-Verbindung (Server-Sent Events):
//!  rooms/{CODE}/host, hostName, perms {add, control, order}, hostSeen – nur der Gastgeber
//!  rooms/{CODE}/state   {track, key, index, playing, position, at, seq, loading} – nur der Gastgeber
//!  rooms/{CODE}/queue   {start, items: [Songs]} – Ausschnitt der Warteschlange, nur der Gastgeber
//!  rooms/{CODE}/members/{uid}       {name, mode: listen|remote, lastSeen} – jedes Mitglied selbst
//!  rooms/{CODE}/commands/{uid}/{id} {type, …} – Wünsche der Mitglieder; der Gastgeber prüft die
//!                                   Rechte, führt sie aus und löscht sie
//!  clock/{uid}                      – Uhrzeitabgleich mit dem Server
//!
//! Gemeinsamer Zeitpunkt: `at` ist Server-Zeit (alle kennen ihren Abstand zur Server-Uhr). Play,
//! Pause und Spulen plant der Gastgeber auf „jetzt + LEAD_MS“, alle (auch er selbst) führen es genau
//! dann aus. Danach wird die Stelle sanft über das Tempo nachgeführt (±5 %, Tonhöhe bleibt), nur
//! bei großem Abstand wird gesprungen.
//! Mitglieder hören entweder selbst mit oder sind nur Fernbedienung (spielen nichts ab, sehen aber
//! Song und Warteschlange).

use std::sync::{atomic::Ordering, Arc, Mutex};

use serde_json::{json, Value};

use crate::{
    player::Track,
    rtdb::{self, StreamEvent},
    store::now_ms,
    App,
};

const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
/// Vorlauf für gemeinsam geplante Befehle (Zeit für Schreiben + Stream zu allen)
pub const LEAD_MS: i64 = 450;
/// So viele Songs der Warteschlange sehen die Mitglieder (ab kurz vor dem laufenden)
const QUEUE_BEFORE: usize = 20;
const QUEUE_WINDOW: usize = 200;
/// Mitglied gilt nach so langer Funkstille als weg
const MEMBER_TIMEOUT_MS: i64 = 90_000;
/// Gastgeber gilt nach so langer Funkstille als weg (er meldet sich alle 30 s)
const HOST_TIMEOUT_MS: i64 = 150_000;

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Mode {
    /// Musik läuft auch auf diesem Gerät
    #[default]
    Listen,
    /// Nur Fernbedienung: kein Ton hier, aber Song und Warteschlange sichtbar
    Remote,
}

impl Mode {
    pub fn as_str(self) -> &'static str {
        match self {
            Mode::Listen => "listen",
            Mode::Remote => "remote",
        }
    }
    pub fn parse(s: &str) -> Mode {
        if s == "remote" {
            Mode::Remote
        } else {
            Mode::Listen
        }
    }
}

/// Was Mitglieder dürfen (der Gastgeber stellt es ein)
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Perms {
    /// Songs zur Warteschlange hinzufügen
    pub add: bool,
    /// Play/Pause, Skip, Spulen, Song in der Warteschlange anspielen
    pub control: bool,
    /// Warteschlange ordnen und Songs entfernen
    pub order: bool,
}

impl Default for Perms {
    fn default() -> Self {
        Perms { add: true, control: false, order: false }
    }
}

impl Perms {
    pub fn to_json(self) -> Value {
        json!({ "add": self.add, "control": self.control, "order": self.order })
    }
    pub fn from_json(v: &Value) -> Perms {
        let d = Perms::default();
        Perms {
            add: v["add"].as_bool().unwrap_or(d.add),
            control: v["control"].as_bool().unwrap_or(d.control),
            order: v["order"].as_bool().unwrap_or(d.order),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Member {
    pub uid: String,
    pub name: String,
    pub mode: Mode,
    /// Server-Zeit der letzten Meldung
    pub last_seen: i64,
}

/// Eigene Warteschlange vor dem Beitreten (kommt beim Verlassen zurück)
#[derive(Clone)]
struct Saved {
    queue: Vec<Track>,
    original: Vec<Track>,
    index: Option<usize>,
    position: f64,
}

#[derive(Clone, Default)]
pub struct Room {
    /// "host" | "guest"
    pub role: String,
    pub code: String,
    pub host_name: String,
    pub uid: String,
    pub members: Vec<Member>,
    pub mode: Mode,
    pub perms: Perms,
    /// Server-Uhr minus eigene Uhr (ms)
    pub offset: i64,
    saved: Option<Saved>,
    // Gastgeber
    seq: u64,
    published: Value,
    /// Bis dahin (eigene Uhr) ist ein geplanter Befehl unterwegs: nichts nachmelden
    pending_until: u64,
    queue_sent: String,
    // Mitglied
    /// Zuletzt gesehener Stand des Gastgebers
    host_state: Value,
    queue_start: usize,
    queue_sig: String,
    host_seen: i64,
    connected: bool,
    /// Welcher Song in der eigenen Wiedergabe geladen ist bzw. lädt
    loaded_key: String,
    load_started: u64,
    /// Gemessene Ladezeit (s) – so weit voraus wird ein neuer Song gestartet
    load_secs: f64,
    /// Bis dahin (eigene Uhr) nicht nachführen (nach Laden/Springen)
    settle_until: u64,
    rate: f32,
}

impl Room {
    pub fn is_host(&self) -> bool {
        self.role == "host"
    }
    fn server_now(&self) -> i64 {
        now_ms() as i64 + self.offset
    }
    /// Lokale Uhrzeit (ms) zu einem Server-Zeitpunkt
    fn local_time(&self, server: i64) -> u64 {
        (server - self.offset).max(0) as u64
    }
}

// --- Reine Rechnungen (getestet) ----------------------------------------------------------

/// Stelle (s), an der der Gastgeber-Stand zur Server-Zeit `server_now` ist
pub fn expected_position(state: &Value, server_now: i64) -> f64 {
    let position = state["position"].as_f64().unwrap_or(0.0);
    let at = state["at"].as_i64().unwrap_or(0);
    let playing = state["playing"].as_bool().unwrap_or(false) && !state["loading"].as_bool().unwrap_or(false);
    let mut p = if playing && server_now > at { position + (server_now - at) as f64 / 1000.0 } else { position };
    let duration = state["track"]["duration"].as_f64().unwrap_or(0.0);
    if duration > 0.0 {
        p = p.min(duration);
    }
    p.max(0.0)
}

#[derive(Debug, PartialEq)]
pub enum Correction {
    /// Tempo leicht ändern (1 = normal)
    Rate(f32),
    /// Zu weit weg: springen
    Seek,
}

/// Wie nachführen bei `diff` = eigene Stelle − erwartete Stelle (s)
pub fn correction(diff: f64, can_rate: bool) -> Correction {
    let limit = if can_rate { 1.0 } else { 1.5 };
    if diff.abs() > limit {
        return Correction::Seek;
    }
    if !can_rate || diff.abs() < 0.03 {
        return Correction::Rate(1.0);
    }
    // Voraus → langsamer; die Änderung wirkt erst nach dem Puffer (~2 s), deshalb sanft
    Correction::Rate((1.0 - (diff * 0.15).clamp(-0.05, 0.05)) as f32)
}

pub fn key_of(track: &Value) -> String {
    let id = match &track["id"] {
        Value::String(s) => s.clone(),
        Value::Number(n) => n.to_string(),
        _ => String::new(),
    };
    if id.is_empty() {
        return String::new();
    }
    format!("{}:{}", track["source"].as_str().unwrap_or(""), id)
}

pub fn track_key(t: &Track) -> String {
    format!("{}:{}", t.source, t.id)
}

/// Song für andere: lokale Pfade bleiben privat
fn shareable(track: &Track) -> Value {
    let mut t = track.clone();
    t.path = None;
    serde_json::to_value(t).unwrap_or(Value::Null)
}

/// Stelle eines Songs: zuerst an der genannten Stelle, sonst irgendwo (Warteschlange hat sich
/// inzwischen verschoben)
pub fn resolve(keys: &[String], index: usize, key: &str) -> Option<usize> {
    if key.is_empty() {
        return (index < keys.len()).then_some(index);
    }
    if keys.get(index).is_some_and(|k| k == key) {
        return Some(index);
    }
    // nächstgelegenen Treffer nehmen
    keys.iter().enumerate().filter(|(_, k)| *k == key).min_by_key(|(i, _)| i.abs_diff(index)).map(|(i, _)| i)
}

/// Ausschnitt der Warteschlange für die Mitglieder: (Beginn, Songs)
pub fn queue_window(len: usize, index: Option<usize>) -> (usize, usize) {
    let start = index.unwrap_or(0).saturating_sub(QUEUE_BEFORE).min(len);
    (start, (start + QUEUE_WINDOW).min(len))
}

/// Stand des Gastgebers, wie er gerade ist
#[derive(Clone, Debug, Default)]
pub struct Snapshot {
    pub track: Option<Track>,
    pub index: Option<usize>,
    pub playing: bool,
    pub position: f64,
    pub loading: bool,
}

/// Muss der Gastgeber seinen Stand neu melden?
pub fn needs_publish(published: &Value, snap: &Snapshot, server_now: i64) -> bool {
    if published.is_null() {
        return true;
    }
    let key = snap.track.as_ref().map(track_key).unwrap_or_default();
    if published["key"].as_str().unwrap_or("") != key
        || published["index"].as_u64().map(|i| i as usize) != snap.index
        || published["loading"].as_bool().unwrap_or(false) != snap.loading
    {
        return true;
    }
    if snap.loading {
        return false;
    }
    if published["playing"].as_bool().unwrap_or(false) != snap.playing {
        return true;
    }
    let expected = expected_position(published, server_now);
    // Spielt: Abweichung (z. B. Netz hat gestockt) melden; pausiert: anders gespult
    (snap.position - expected).abs() > if snap.playing { 0.35 } else { 0.5 }
}

/// Wunsch eines Mitglieds an den Gastgeber
#[derive(Clone, Debug, PartialEq)]
pub enum Cmd {
    Play,
    Pause,
    Seek(f64),
    Next,
    Prev,
    Jump { index: usize, key: String },
    Add { tracks: Vec<Value>, next: bool },
    Move { from: usize, to: usize, key: String },
    Remove { index: usize, key: String },
    Clear,
}

impl Cmd {
    pub fn to_json(&self) -> Value {
        match self {
            Cmd::Play => json!({ "type": "play" }),
            Cmd::Pause => json!({ "type": "pause" }),
            Cmd::Seek(p) => json!({ "type": "seek", "position": p }),
            Cmd::Next => json!({ "type": "next" }),
            Cmd::Prev => json!({ "type": "prev" }),
            Cmd::Jump { index, key } => json!({ "type": "jump", "index": index, "key": key }),
            Cmd::Add { tracks, next } => json!({ "type": "add", "tracks": tracks, "next": next }),
            Cmd::Move { from, to, key } => json!({ "type": "move", "from": from, "to": to, "key": key }),
            Cmd::Remove { index, key } => json!({ "type": "remove", "index": index, "key": key }),
            Cmd::Clear => json!({ "type": "clear" }),
        }
    }

    pub fn parse(v: &Value) -> Option<Cmd> {
        let index = |name: &str| v[name].as_u64().map(|i| i as usize);
        let key = || v["key"].as_str().unwrap_or("").to_string();
        Some(match v["type"].as_str()? {
            "play" => Cmd::Play,
            "pause" => Cmd::Pause,
            "seek" => Cmd::Seek(v["position"].as_f64().filter(|p| p.is_finite() && *p >= 0.0)?),
            "next" => Cmd::Next,
            "prev" => Cmd::Prev,
            "jump" => Cmd::Jump { index: index("index")?, key: key() },
            "add" => {
                let tracks: Vec<Value> = rtdb::as_list(&v["tracks"]).into_iter().filter(|t| !key_of(t).is_empty()).take(100).collect();
                if tracks.is_empty() {
                    return None;
                }
                Cmd::Add { tracks, next: v["next"].as_bool().unwrap_or(false) }
            }
            "move" => Cmd::Move { from: index("from")?, to: index("to")?, key: key() },
            "remove" => Cmd::Remove { index: index("index")?, key: key() },
            "clear" => Cmd::Clear,
            _ => return None,
        })
    }

    pub fn allowed(&self, p: &Perms) -> bool {
        match self {
            Cmd::Play | Cmd::Pause | Cmd::Seek(_) | Cmd::Next | Cmd::Prev | Cmd::Jump { .. } => p.control,
            Cmd::Add { .. } => p.add,
            Cmd::Move { .. } | Cmd::Remove { .. } | Cmd::Clear => p.order,
        }
    }
}

/// Bedienung, die im Raum umgeleitet wird (siehe `together_intercept`)
pub enum Ctl {
    Toggle,
    Seek(f64),
    Next,
    Prev,
    Jump(usize),
    Add { tracks: Vec<Track>, next: bool },
    Move(usize, usize),
    Remove(usize),
    Clear,
}

fn new_code() -> String {
    if std::env::var_os("WAVELY_TEST_STEPS").is_some() {
        if let Ok(code) = std::env::var("WAVELY_TEST_ROOM") {
            return code;
        }
    }
    use rand::Rng;
    let mut rng = rand::rng();
    (0..6).map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char).collect()
}

fn normalize_code(code: &str) -> String {
    code.to_uppercase().chars().filter(|c| c.is_ascii_alphanumeric()).collect()
}

/// Wo das Raum-Menü zuletzt aufging (zum Wiederöffnen nach einem Schalter)
static MENU_AT: Mutex<(f32, f32)> = Mutex::new((900.0, 560.0));

impl App {
    fn room_alive(self: &Arc<Self>, generation: u64) -> bool {
        self.room_generation.load(Ordering::SeqCst) == generation
    }

    fn with_room<R>(&self, f: impl FnOnce(&mut Room) -> R) -> Option<R> {
        self.room.lock().unwrap().as_mut().map(f)
    }

    /// Im Raum als Mitglied (nicht Gastgeber)?
    pub fn together_member(&self) -> Option<Mode> {
        self.room.lock().unwrap().as_ref().filter(|r| !r.is_host()).map(|r| r.mode)
    }

    /// Gerade mit mindestens einer weiteren Person im Raum? (Wochen-Challenge „zusammen hören“)
    pub fn together_with_others(&self) -> bool {
        let room = self.room.lock().unwrap();
        let Some(r) = room.as_ref() else { return false };
        if !r.is_host() {
            return r.connected;
        }
        let now = r.server_now();
        r.members.iter().any(|m| m.uid != r.uid && now - m.last_seen < MEMBER_TIMEOUT_MS)
    }

    /// Stelle, die gerade zu hören ist (genauer als der letzte Fortschritts-Stand)
    fn audio_position(self: &Arc<Self>) -> f64 {
        #[cfg(windows)]
        if self.spotify_active() {
            return self.state.lock().unwrap().position;
        }
        let s = self.state.lock().unwrap();
        if s.generation == 0 || s.loading {
            return s.position;
        }
        drop(s);
        self.engine.played_seconds()
    }

    fn snapshot(self: &Arc<Self>) -> Snapshot {
        let position = self.audio_position();
        let s = self.state.lock().unwrap();
        Snapshot { track: s.current().cloned(), index: s.index, playing: s.playing, position, loading: s.loading }
    }

    fn state_json(snap: &Snapshot, at: i64, seq: u64) -> Value {
        json!({
            "track": snap.track.as_ref().map(shareable).unwrap_or(Value::Null),
            "key": snap.track.as_ref().map(track_key).unwrap_or_default(),
            "index": snap.index,
            "playing": snap.playing && !snap.loading,
            "loading": snap.loading,
            "position": snap.position,
            "at": at,
            "seq": seq,
        })
    }

    fn queue_json(self: &Arc<Self>) -> (String, Value) {
        let s = self.state.lock().unwrap();
        let (start, end) = queue_window(s.queue.len(), s.index);
        let items: Vec<Value> = s.queue[start..end].iter().map(shareable).collect();
        let sig = crate::account::fnv_hash(&format!("{start}|{}", s.queue[start..end].iter().map(track_key).collect::<Vec<_>>().join("|")));
        (sig, json!({ "start": start, "items": items }))
    }

    /// Ton wieder wie in den Einstellungen (Tempo); im Raum spielen alle mit Tempo 1
    fn restore_sound(self: &Arc<Self>) {
        self.apply_sound();
    }

    // --- Gastgeber ------------------------------------------------------------------------

    pub fn together_start(self: &Arc<Self>) {
        let Some(session) = self.account.logged_in() else {
            self.toast("Bitte zuerst im Wavely-Konto anmelden (Einstellungen).", true);
            return;
        };
        let app = self.clone();
        self.rt.spawn(async move {
            app.together_leave_now().await;
            let offset = match rtdb::server_offset(&app, &session.uid).await {
                Ok(o) => o,
                Err(e) => {
                    let a = app.clone();
                    return app.toast_problem_retry("zusammen", "Der Raum konnte nicht geöffnet werden", &e, Some(move || a.together_start()));
                }
            };
            let code = new_code();
            let snap = app.snapshot();
            let server = now_ms() as i64 + offset;
            let state = App::state_json(&snap, server, 1);
            let (sig, queue) = app.queue_json();
            let data = json!({
                "host": session.uid,
                "hostName": session.name,
                "perms": Perms::default().to_json(),
                "hostSeen": rtdb::server_timestamp(),
                "state": state,
                "queue": queue,
            });
            if let Err(e) = rtdb::put(&app, &format!("rooms/{code}"), &data).await {
                let a = app.clone();
                app.toast_problem_retry("zusammen", "Der Raum konnte nicht geöffnet werden", &e, Some(move || a.together_start()));
                return;
            }
            app.engine.set_rate(1.0);
            *app.room.lock().unwrap() = Some(Room {
                role: "host".into(),
                code: code.clone(),
                host_name: session.name.clone(),
                uid: session.uid.clone(),
                offset,
                seq: 1,
                published: state,
                queue_sent: sig,
                rate: 1.0,
                ..Default::default()
            });
            let generation = app.room_generation.fetch_add(1, Ordering::SeqCst) + 1;
            app.toast(&format!("Zusammen hören: Code {code} – Einladungslink wavely://join/{code}"), false);
            app.sync_together();
            app.send_presence();

            // Mitglieder live mitbekommen
            let a = app.clone();
            let mut tree = Value::Null;
            app.rt.spawn(rtdb::listen(app.clone(), format!("rooms/{code}/members"), {
                let a = a.clone();
                move || a.room_alive(generation)
            }, move |event| {
                rtdb::apply(&mut tree, &event);
                let members = parse_members(&tree);
                a.with_room(|r| r.members = members);
                a.sync_together();
            }));

            // Befehle der Mitglieder
            let a = app.clone();
            let mut seen = std::collections::HashSet::new();
            app.rt.spawn(rtdb::listen(app.clone(), format!("rooms/{code}/commands"), {
                let a = a.clone();
                move || a.room_alive(generation)
            }, move |event| {
                let mut commands = Vec::new();
                match &event {
                    StreamEvent::Put { path, data } | StreamEvent::Patch { path, data } => {
                        collect_commands(path, data, matches!(event, StreamEvent::Patch { .. }), &mut commands);
                    }
                    StreamEvent::Denied(m) => a.toast(&format!("Zusammen hören: {m}"), true),
                    _ => {}
                }
                for (uid, id, value) in commands {
                    if seen.insert(format!("{uid}/{id}")) {
                        a.host_command(&uid, &id, &value);
                    }
                }
            }));

            // Eigenen Stand melden, sobald er sich ändert (lokal alle 150 ms nachsehen)
            let mut tick = 0u64;
            loop {
                tokio::time::sleep(std::time::Duration::from_millis(150)).await;
                if !app.room_alive(generation) {
                    return;
                }
                tick += 1;
                let snap = app.snapshot();
                let publish = app.with_room(|r| {
                    if now_ms() < r.pending_until || !needs_publish(&r.published, &snap, r.server_now()) {
                        return None;
                    }
                    r.seq += 1;
                    let state = App::state_json(&snap, r.server_now(), r.seq);
                    r.published = state.clone();
                    Some(state)
                });
                let Some(publish) = publish else { return };
                if let Some(state) = publish {
                    let _ = rtdb::put(&app, &format!("rooms/{code}/state"), &state).await;
                }
                let (sig, queue) = app.queue_json();
                if app.with_room(|r| r.queue_sent != sig).unwrap_or(false) {
                    if rtdb::put(&app, &format!("rooms/{code}/queue"), &queue).await.is_ok() {
                        app.with_room(|r| r.queue_sent = sig);
                    }
                }
                if tick % 200 == 0 {
                    let _ = rtdb::patch(&app, &format!("rooms/{code}"), &json!({ "hostSeen": rtdb::server_timestamp() })).await;
                }
            }
        });
    }

    /// Gastgeber: Play/Pause/Spulen auf „jetzt + LEAD_MS“ planen; alle führen es dann gleichzeitig aus
    fn host_schedule(self: &Arc<Self>, playing: Option<bool>, seek: Option<f64>) {
        let snap = self.snapshot();
        if snap.track.is_none() {
            return;
        }
        let want = playing.unwrap_or(snap.playing);
        let position = seek.unwrap_or(snap.position + if snap.playing { LEAD_MS as f64 / 1000.0 } else { 0.0 });
        let scheduled = self.with_room(|r| {
            let at = r.server_now() + LEAD_MS;
            r.seq += 1;
            let snap = Snapshot { playing: want, position, loading: false, ..snap.clone() };
            let state = App::state_json(&snap, at, r.seq);
            r.published = state.clone();
            r.pending_until = now_ms() + LEAD_MS as u64 + 400;
            (r.code.clone(), state)
        });
        let Some((code, state)) = scheduled else { return };
        let app = self.clone();
        self.rt.spawn(async move {
            let _ = rtdb::put(&app, &format!("rooms/{code}/state"), &state).await;
        });
        // Anzeige sofort, Ton zum geplanten Zeitpunkt
        if let Some(p) = seek {
            let duration = self.state.lock().unwrap().duration;
            self.ui(move |ui| crate::show_position(ui, p, duration));
        }
        let app = self.clone();
        self.rt.spawn(async move {
            tokio::time::sleep(std::time::Duration::from_millis(LEAD_MS as u64)).await;
            let _ = slint::invoke_from_event_loop(move || {
                if let Some(p) = seek {
                    app.seek_now(p);
                }
                app.set_playing_now(want);
            });
        });
    }

    /// Gastgeber: Wunsch eines Mitglieds ausführen (wenn erlaubt) und aus der Datenbank löschen
    fn host_command(self: &Arc<Self>, uid: &str, id: &str, value: &Value) {
        let Some((code, perms, name)) = self.with_room(|r| {
            let name = r.members.iter().find(|m| m.uid == uid).map(|m| m.name.clone()).unwrap_or_else(|| "Jemand".into());
            (r.code.clone(), r.perms, name)
        }) else {
            return;
        };
        let app = self.clone();
        let path = format!("rooms/{code}/commands/{uid}/{id}");
        self.rt.spawn(async move {
            let _ = rtdb::delete(&app, &path).await;
        });
        let Some(cmd) = Cmd::parse(value) else { return };
        if !cmd.allowed(&perms) {
            return;
        }
        let app = self.clone();
        let _ = slint::invoke_from_event_loop(move || app.host_execute(cmd, &name));
    }

    fn host_execute(self: &Arc<Self>, cmd: Cmd, from: &str) {
        let keys: Vec<String> = self.state.lock().unwrap().queue.iter().map(track_key).collect();
        match cmd {
            Cmd::Play => self.host_schedule(Some(true), None),
            Cmd::Pause => self.host_schedule(Some(false), None),
            Cmd::Seek(p) => self.host_schedule(None, Some(p)),
            Cmd::Next => self.next(),
            Cmd::Prev => self.previous(),
            Cmd::Jump { index, key } => {
                if let Some(i) = resolve(&keys, index, &key) {
                    self.load(i, 0.0);
                }
            }
            Cmd::Add { tracks, next } => {
                let tracks: Vec<Track> = tracks.into_iter().filter_map(|t| serde_json::from_value(t).ok()).collect();
                let Some(first) = tracks.first().map(|t| t.title.clone()) else { return };
                let n = tracks.len();
                let at = {
                    let s = self.state.lock().unwrap();
                    if next {
                        s.index.map_or(0, |i| i + 1)
                    } else {
                        s.auto_from.unwrap_or(s.queue.len()).min(s.queue.len())
                    }
                };
                self.queue_insert_with(tracks, at, false);
                if n == 1 {
                    self.toast(&format!("{from} hat „{first}“ hinzugefügt"), false);
                } else {
                    self.toast(&format!("{from} hat {n} Songs hinzugefügt"), false);
                }
            }
            Cmd::Move { from, to, key } => {
                if let Some(i) = resolve(&keys, from, &key) {
                    self.queue_move_now(i, to.min(keys.len().saturating_sub(1)));
                }
            }
            Cmd::Remove { index, key } => {
                if let Some(i) = resolve(&keys, index, &key) {
                    self.remove_from_queue_now(i);
                }
            }
            Cmd::Clear => self.queue_clear_now(),
        }
    }

    pub fn together_set_perm(self: &Arc<Self>, which: &str) {
        let Some((code, perms)) = self.with_room(|r| {
            if !r.is_host() {
                return None;
            }
            match which {
                "add" => r.perms.add = !r.perms.add,
                "control" => r.perms.control = !r.perms.control,
                "order" => r.perms.order = !r.perms.order,
                _ => {}
            }
            Some((r.code.clone(), r.perms))
        })
        .flatten() else {
            return;
        };
        let app = self.clone();
        self.rt.spawn(async move {
            if let Err(e) = rtdb::put(&app, &format!("rooms/{code}/perms"), &perms.to_json()).await {
                app.toast(&format!("Rechte nicht gespeichert: {e}"), true);
            }
        });
        let (x, y) = *MENU_AT.lock().unwrap();
        self.open_together_menu(x, y);
    }

    // --- Mitglied ---------------------------------------------------------------------------

    pub fn together_join(self: &Arc<Self>, code: String) {
        self.together_join_as(code, Mode::Listen);
    }

    pub fn together_join_as(self: &Arc<Self>, code: String, mode: Mode) {
        let Some(session) = self.account.logged_in() else {
            self.toast("Zum Mithören bitte zuerst im Wavely-Konto anmelden (Einstellungen).", true);
            return;
        };
        let code = normalize_code(&code);
        if code.len() != 6 {
            self.toast("Der Code hat 6 Zeichen.", true);
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            app.together_leave_now().await;
            let retry = {
                let a = app.clone();
                let code = code.clone();
                move || a.together_join_as(code.clone(), mode)
            };
            let offset = match rtdb::server_offset(&app, &session.uid).await {
                Ok(o) => o,
                Err(e) => return app.toast_problem_retry("zusammen", "Beitreten hat nicht geklappt", &e, Some(retry)),
            };
            let room = match rtdb::get(&app, &format!("rooms/{code}")).await {
                Ok(room) if room["host"].is_string() => room,
                Ok(_) => return app.toast("Diesen Raum gibt es nicht (mehr).", true),
                Err(e) => return app.toast_problem_retry("zusammen", "Beitreten hat nicht geklappt", &e, Some(retry)),
            };
            if room["host"].as_str() == Some(session.uid.as_str()) {
                return app.toast("Das ist dein eigener Raum.", true);
            }
            let member = format!("rooms/{code}/members/{}", session.uid);
            let me = json!({ "name": session.name, "mode": mode.as_str(), "lastSeen": rtdb::server_timestamp() });
            if let Err(e) = rtdb::put(&app, &member, &me).await {
                return app.toast_problem_retry("zusammen", "Beitreten hat nicht geklappt", &e, Some(retry));
            }
            let host_name = room["hostName"].as_str().unwrap_or("Jemand").to_string();
            let saved = {
                let s = app.state.lock().unwrap();
                Saved { queue: s.queue.clone(), original: s.original.clone(), index: s.index, position: s.position }
            };
            *app.room.lock().unwrap() = Some(Room {
                role: "guest".into(),
                code: code.clone(),
                host_name: host_name.clone(),
                uid: session.uid.clone(),
                mode,
                offset,
                saved: Some(saved),
                load_secs: 1.5,
                rate: 1.0,
                host_seen: now_ms() as i64 + offset,
                ..Default::default()
            });
            app.autoplay_blocked.store(true, Ordering::Relaxed);
            app.engine.set_rate(1.0);
            let generation = app.room_generation.fetch_add(1, Ordering::SeqCst) + 1;
            let _ = slint::invoke_from_event_loop({
                let a = app.clone();
                move || {
                    if mode == Mode::Remote {
                        a.stop_own_audio();
                    }
                }
            });
            app.toast(
                &match mode {
                    Mode::Listen => format!("Du hörst jetzt mit {host_name} zusammen"),
                    Mode::Remote => format!("Du bist jetzt Fernbedienung für {host_name}"),
                },
                false,
            );
            app.sync_together();

            // Live zuhören: ganzer Raum
            let a = app.clone();
            let mut tree = Value::Null;
            app.rt.spawn(rtdb::listen(app.clone(), format!("rooms/{code}"), {
                let a = a.clone();
                move || a.room_alive(generation)
            }, move |event| {
                match &event {
                    StreamEvent::Connected => {
                        a.with_room(|r| r.connected = true);
                        return;
                    }
                    StreamEvent::Lost(_) => {
                        a.with_room(|r| r.connected = false);
                        return;
                    }
                    StreamEvent::Denied(m) => {
                        a.with_room(|r| r.connected = false);
                        a.toast(&format!("Zusammen hören: {m}"), true);
                        return;
                    }
                    _ => {}
                }
                rtdb::apply(&mut tree, &event);
                a.member_update(&tree, generation);
            }));

            // Nachführen (Ton) bzw. Anzeige weiterlaufen lassen (Fernbedienung)
            let mut tick = 0u64;
            loop {
                tokio::time::sleep(std::time::Duration::from_millis(250)).await;
                if !app.room_alive(generation) {
                    return;
                }
                tick += 1;
                let a = app.clone();
                let _ = slint::invoke_from_event_loop(move || a.member_tick(false));
                if tick % 120 == 0 {
                    let _ = rtdb::patch(&app, &member, &json!({ "lastSeen": rtdb::server_timestamp() })).await;
                }
                let gone = app.with_room(|r| r.connected && r.server_now() - r.host_seen > HOST_TIMEOUT_MS).unwrap_or(false);
                if gone {
                    app.toast(&format!("Die Verbindung zu {host_name} ist weg – „Zusammen hören“ beendet"), true);
                    app.together_leave_now().await;
                    return;
                }
            }
        });
    }

    /// Mitglied: neuer Stand aus dem Stream
    fn member_update(self: &Arc<Self>, tree: &Value, generation: u64) {
        if !tree["host"].is_string() {
            // Raum gelöscht: der Gastgeber hat beendet
            let host = self.room.lock().unwrap().as_ref().map(|r| r.host_name.clone()).unwrap_or_default();
            let app = self.clone();
            self.rt.spawn(async move {
                if app.room_alive(generation) {
                    app.toast(&format!("{host} hat „Zusammen hören“ beendet"), false);
                    app.together_leave_now().await;
                }
            });
            return;
        }
        let queue_items = rtdb::as_list(&tree["queue"]["items"]);
        let queue_start = tree["queue"]["start"].as_u64().unwrap_or(0) as usize;
        let queue_sig = crate::account::fnv_hash(&format!("{queue_start}|{}", queue_items.iter().map(key_of).collect::<Vec<_>>().join("|")));
        let state = tree["state"].clone();
        let Some((queue_changed, state_changed, exact_at, perms_changed)) = self.with_room(|r| {
            let perms = Perms::from_json(&tree["perms"]);
            let perms_changed = perms != r.perms;
            r.perms = perms;
            r.host_name = tree["hostName"].as_str().unwrap_or(&r.host_name).to_string();
            r.members = parse_members(&tree["members"]);
            if let Some(seen) = tree["hostSeen"].as_i64() {
                r.host_seen = seen;
            }
            r.host_seen = r.host_seen.max(state["at"].as_i64().unwrap_or(0).min(r.server_now()));
            let queue_changed = queue_sig != r.queue_sig;
            r.queue_sig = queue_sig;
            r.queue_start = queue_start;
            let changed = state["seq"] != r.host_state["seq"] || state["key"] != r.host_state["key"];
            let now = r.server_now();
            // Echter Sprung (Play/Pause, Spulen, Songwechsel) → sofort angleichen; nur nachgemeldete
            // Abweichung (Netz beim Gastgeber hat gestockt) → sanft nachführen
            let jump = r.host_state.is_null()
                || state["key"] != r.host_state["key"]
                || state["playing"] != r.host_state["playing"]
                || state["loading"] != r.host_state["loading"]
                || (expected_position(&state, now) - expected_position(&r.host_state, now)).abs() > 0.8;
            let state_changed = changed && jump;
            r.host_state = state.clone();
            // Auf einen künftigen Zeitpunkt geplant?
            let at = state["at"].as_i64().unwrap_or(0);
            let exact_at = (changed && at > now).then(|| r.local_time(at));
            (queue_changed, state_changed, exact_at, perms_changed)
        }) else {
            return;
        };
        if perms_changed {
            self.sync_together();
        }
        if queue_changed {
            let tracks: Vec<Track> = queue_items.into_iter().filter_map(|t| serde_json::from_value(t).ok()).collect();
            let app = self.clone();
            let _ = slint::invoke_from_event_loop(move || app.member_queue(tracks));
        }
        if let Some(due) = exact_at {
            let app = self.clone();
            let seq = state["seq"].clone();
            self.rt.spawn(async move {
                let wait = due.saturating_sub(now_ms());
                tokio::time::sleep(std::time::Duration::from_millis(wait)).await;
                let current = app.with_room(|r| r.host_state["seq"] == seq).unwrap_or(false);
                if current {
                    let _ = slint::invoke_from_event_loop(move || app.member_tick(true));
                }
            });
        } else if state_changed {
            let app = self.clone();
            let _ = slint::invoke_from_event_loop(move || app.member_tick(true));
        }
    }

    /// Mitglied: Warteschlange des Gastgebers übernehmen (der laufende Song bleibt geladen)
    fn member_queue(self: &Arc<Self>, tracks: Vec<Track>) {
        {
            let mut s = self.state.lock().unwrap();
            let current = s.current().map(track_key);
            s.queue = tracks.clone();
            s.original = tracks;
            s.auto_from = None;
            let keys: Vec<String> = s.queue.iter().map(track_key).collect();
            s.index = current.and_then(|k| resolve(&keys, s.index.unwrap_or(0), &k)).or(if keys.is_empty() { None } else { s.index.filter(|i| *i < keys.len()) });
        }
        self.sync_queue();
        self.sync_player();
        self.member_tick(false);
    }

    /// Index des Gastgeber-Songs in der eigenen Warteschlange (fehlt er, kommt er allein hinein)
    fn member_index_for(self: &Arc<Self>, state: &Value, queue_start: usize) -> Option<usize> {
        let track: Track = serde_json::from_value(state["track"].clone()).ok()?;
        if track.id.is_empty() {
            return None;
        }
        let key = track_key(&track);
        let mut s = self.state.lock().unwrap();
        let keys: Vec<String> = s.queue.iter().map(track_key).collect();
        let index = state["index"].as_u64().map(|i| (i as usize).saturating_sub(queue_start)).unwrap_or(0);
        if let Some(i) = resolve(&keys, index, &key) {
            return Some(i);
        }
        s.queue = vec![track.clone()];
        s.original = vec![track];
        Some(0)
    }

    /// Mitglied: dem Gastgeber folgen. `exact` = genau jetzt ist der geplante Zeitpunkt (bzw. ein
    /// neuer Stand oder Songstart): Play/Pause und Stelle sofort angleichen. Sonst sanft nachführen.
    fn member_tick(self: &Arc<Self>, exact: bool) {
        let Some((state, mode, server, queue_start, loaded_key, settle_until, load_secs)) = self.with_room(|r| {
            (r.host_state.clone(), r.mode, r.server_now(), r.queue_start, r.loaded_key.clone(), r.settle_until, r.load_secs)
        }) else {
            return;
        };
        if self.together_member().is_none() || state.is_null() {
            return;
        }
        let host_key = key_of(&state["track"]);
        let expected = expected_position(&state, server);
        let want = state["playing"].as_bool().unwrap_or(false) && !state["loading"].as_bool().unwrap_or(false);
        let index = self.member_index_for(&state, queue_start);

        if mode == Mode::Remote {
            let changed = {
                let mut s = self.state.lock().unwrap();
                let before = (s.index, s.playing, s.loading);
                if let Some(i) = index {
                    s.index = Some(i);
                    s.duration = s.queue[i].duration;
                }
                s.playing = want;
                s.loading = state["loading"].as_bool().unwrap_or(false);
                s.position = expected;
                before != (s.index, s.playing, s.loading)
            };
            if changed {
                self.sync_queue();
                self.sync_player();
            }
            let duration = self.state.lock().unwrap().duration;
            self.ui(move |ui| crate::show_position(ui, expected, duration));
            return;
        }

        // Selbst mithören
        let Some(index) = index else { return };
        if loaded_key != host_key {
            // Neuer Song: so weit voraus starten, wie das Laden zuletzt gedauert hat
            let start = if want { expected + load_secs } else { expected };
            self.with_room(|r| {
                r.loaded_key = host_key.clone();
                r.load_started = now_ms();
                r.settle_until = now_ms() + 2500;
            });
            self.load(index, start);
            return;
        }
        let (loading, mine, generation) = {
            let mut s = self.state.lock().unwrap();
            // Warteschlange hat sich verschoben, derselbe Song läuft weiter
            if s.index != Some(index) && s.queue.get(index).map(track_key).as_deref() == Some(host_key.as_str()) {
                s.index = Some(index);
            }
            (s.loading, s.playing, s.generation)
        };
        if loading || generation == 0 {
            return;
        }
        #[cfg(windows)]
        let can_rate = !self.spotify_active();
        #[cfg(not(windows))]
        let can_rate = true;
        let position = self.audio_position();
        if exact {
            if (position - expected).abs() > 0.15 {
                self.seek_now(expected);
            }
            self.set_playing_now(want);
            self.member_rate(1.0);
            self.with_room(|r| r.settle_until = now_ms() + 1500);
            return;
        }
        if now_ms() < settle_until {
            return;
        }
        if want != mine {
            if (position - expected).abs() > 0.3 {
                self.seek_now(expected);
            }
            self.set_playing_now(want);
            self.with_room(|r| r.settle_until = now_ms() + 1500);
            return;
        }
        if !want {
            return;
        }
        match correction(position - expected, can_rate) {
            Correction::Seek => {
                self.member_rate(1.0);
                self.seek_now(expected + 0.1);
                self.with_room(|r| r.settle_until = now_ms() + 2500);
            }
            Correction::Rate(rate) => self.member_rate(rate),
        }
    }

    fn member_rate(self: &Arc<Self>, rate: f32) {
        let changed = self.with_room(|r| std::mem::replace(&mut r.rate, rate) != rate).unwrap_or(false);
        if changed {
            self.engine.set_rate(rate);
        }
    }

    /// Mitglied: Song läuft an (aus `on_audio`) – Ladezeit merken und sofort angleichen
    pub fn together_started(self: &Arc<Self>) {
        if self.together_member() != Some(Mode::Listen) {
            return;
        }
        self.with_room(|r| {
            if r.load_started > 0 {
                let took = (now_ms().saturating_sub(r.load_started)) as f64 / 1000.0;
                r.load_secs = (r.load_secs * 0.5 + took.clamp(0.3, 5.0) * 0.5).clamp(0.3, 5.0);
                r.load_started = 0;
            }
        });
        self.member_tick(true);
    }

    /// Ton auf diesem Gerät aus (Fernbedienung)
    fn stop_own_audio(self: &Arc<Self>) {
        self.engine.send(crate::audio::Command::Stop);
        #[cfg(windows)]
        self.spotify_stop();
        {
            let mut s = self.state.lock().unwrap();
            s.generation = 0;
            s.playing = false;
            s.loading = false;
        }
        self.with_room(|r| r.loaded_key.clear());
        self.sync_player();
    }

    pub fn together_set_mode(self: &Arc<Self>, mode: Mode) {
        let Some((code, uid, changed)) = self.with_room(|r| {
            let changed = r.mode != mode;
            r.mode = mode;
            r.loaded_key.clear();
            (r.code.clone(), r.uid.clone(), changed)
        }) else {
            return;
        };
        if !changed {
            return;
        }
        match mode {
            Mode::Remote => self.stop_own_audio(),
            Mode::Listen => {
                self.engine.set_rate(1.0);
                self.member_tick(false);
            }
        }
        let app = self.clone();
        self.rt.spawn(async move {
            let _ = rtdb::patch(&app, &format!("rooms/{code}/members/{uid}"), &json!({ "mode": mode.as_str() })).await;
        });
        self.toast(
            match mode {
                Mode::Listen => "Du hörst jetzt selbst mit",
                Mode::Remote => "Nur Fernbedienung: hier läuft kein Ton",
            },
            false,
        );
        self.sync_together();
    }

    /// Bedienung im Raum umleiten. `true` = erledigt (nicht selbst ausführen).
    /// Gastgeber: Play/Pause/Spulen werden auf einen gemeinsamen Zeitpunkt geplant.
    /// Mitglied: alles geht als Wunsch an den Gastgeber (wenn erlaubt).
    pub fn together_intercept(self: &Arc<Self>, ctl: Ctl) -> bool {
        let Some((host, code, uid, perms, host_name, host_playing, queue_start)) = self.room.lock().unwrap().as_ref().map(|r| {
            (r.is_host(), r.code.clone(), r.uid.clone(), r.perms, r.host_name.clone(), r.host_state["playing"].as_bool().unwrap_or(false), r.queue_start)
        }) else {
            return false;
        };
        if host {
            let loaded = self.state.lock().unwrap().generation != 0;
            match ctl {
                Ctl::Toggle if loaded => {
                    let playing = self.state.lock().unwrap().playing;
                    self.host_schedule(Some(!playing), None);
                    true
                }
                Ctl::Seek(p) if loaded => {
                    self.host_schedule(None, Some(p));
                    true
                }
                _ => false,
            }
        } else {
            let key_at = |i: usize| self.state.lock().unwrap().queue.get(i).map(track_key).unwrap_or_default();
            let (cmd, note) = match ctl {
                Ctl::Toggle => (if host_playing { Cmd::Pause } else { Cmd::Play }, None),
                Ctl::Seek(p) => (Cmd::Seek(p), None),
                Ctl::Next => (Cmd::Next, None),
                Ctl::Prev => (Cmd::Prev, None),
                Ctl::Jump(i) => (Cmd::Jump { index: i + queue_start, key: key_at(i) }, None),
                Ctl::Add { tracks, next } => {
                    let note = match tracks.as_slice() {
                        [t] => format!("„{}“ an {host_name} geschickt", t.title),
                        many => format!("{} Songs an {host_name} geschickt", many.len()),
                    };
                    (Cmd::Add { tracks: tracks.iter().map(shareable).collect(), next }, Some(note))
                }
                Ctl::Move(from, to) => (Cmd::Move { from: from + queue_start, to: to + queue_start, key: key_at(from) }, None),
                Ctl::Remove(i) => (Cmd::Remove { index: i + queue_start, key: key_at(i) }, None),
                Ctl::Clear => (Cmd::Clear, None),
            };
            if !cmd.allowed(&perms) {
                let what = match cmd {
                    Cmd::Add { .. } => "Songs hinzufügen",
                    Cmd::Move { .. } | Cmd::Remove { .. } | Cmd::Clear => "die Warteschlange ändern",
                    _ => "die Wiedergabe steuern",
                };
                self.toast(&format!("In diesem Raum darf nur {host_name} {what}."), true);
                return true;
            }
            let app = self.clone();
            self.rt.spawn(async move {
                let mut body = cmd.to_json();
                body["at"] = rtdb::server_timestamp();
                match rtdb::push(&app, &format!("rooms/{code}/commands/{uid}"), &body).await {
                    Ok(_) => {
                        if let Some(note) = note {
                            app.toast(&note, false);
                        }
                    }
                    Err(e) => app.toast(&format!("Nicht angekommen: {e}"), true),
                }
            });
            true
        }
    }

    /// Testmodus: Stand ausgeben (Uhrzeit, eigene Stelle, erwartete Stelle des Gastgebers)
    pub fn together_log(self: &Arc<Self>, label: &str) {
        let position = self.audio_position();
        let (title, queue, playing, index) = {
            let s = self.state.lock().unwrap();
            (s.current().map(|t| t.id.clone()).unwrap_or_default(), s.queue.iter().map(|t| t.id.clone()).collect::<Vec<_>>().join(","), s.playing, s.index)
        };
        let line = self.with_room(|r| {
            let server = r.server_now();
            let reference = if r.is_host() { &r.published } else { &r.host_state };
            let expected = expected_position(reference, server);
            let members: Vec<String> = r.members.iter().map(|m| format!("{}:{}", m.name, m.mode.as_str())).collect();
            format!(
                "role={} mode={} server={server} offset={} perms={:?} members=[{}] expected={expected:.3} diff={:+.3} rate={}",
                r.role,
                r.mode.as_str(),
                r.offset,
                r.perms,
                members.join(","),
                position - expected,
                r.rate
            )
        });
        eprintln!(
            "[together] {label} local={} song={title} index={index:?} playing={playing} pos={position:.3} queue=[{queue}] {}",
            now_ms(),
            line.unwrap_or_else(|| "kein Raum".into())
        );
    }

    // --- Verlassen -------------------------------------------------------------------------

    async fn together_leave_now(self: &Arc<Self>) {
        self.room_generation.fetch_add(1, Ordering::SeqCst);
        self.autoplay_blocked.store(false, Ordering::Relaxed);
        let room = self.room.lock().unwrap().take();
        self.sync_together();
        let Some(room) = room else { return };
        self.restore_sound();
        if room.is_host() {
            let _ = rtdb::delete(self, &format!("rooms/{}", room.code)).await;
        } else {
            let _ = rtdb::delete(self, &format!("rooms/{}/commands/{}", room.code, room.uid)).await;
            let _ = rtdb::delete(self, &format!("rooms/{}/members/{}", room.code, room.uid)).await;
            // Eigene Warteschlange zurück (pausiert)
            if let Some(saved) = room.saved {
                let app = self.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    app.engine.send(crate::audio::Command::Stop);
                    #[cfg(windows)]
                    app.spotify_stop();
                    {
                        let mut s = app.state.lock().unwrap();
                        s.queue = saved.queue;
                        s.original = saved.original;
                        s.index = saved.index;
                        s.position = saved.position;
                        s.auto_from = None;
                        s.generation = 0;
                        s.playing = false;
                        s.loading = false;
                        s.duration = s.current().map(|t| t.duration).unwrap_or(0.0);
                    }
                    app.sync_queue();
                    app.sync_player();
                    let (p, d) = {
                        let s = app.state.lock().unwrap();
                        (s.position, s.duration)
                    };
                    app.ui(move |ui| crate::show_position(ui, p, d));
                });
            }
        }
        self.send_presence();
    }

    pub async fn together_leave_async(self: &Arc<Self>) {
        self.together_leave_now().await;
    }

    pub fn together_leave(self: &Arc<Self>) {
        let app = self.clone();
        self.rt.spawn(async move {
            app.together_leave_now().await;
            app.toast("„Zusammen hören“ beendet", false);
        });
    }

    // --- Oberfläche ------------------------------------------------------------------------

    /// Menü am Knopf in der Player-Leiste
    pub fn open_together_menu(self: &Arc<Self>, x: f32, y: f32) {
        *MENU_AT.lock().unwrap() = (x, y);
        let room = self.room.lock().unwrap().clone();
        let item = |id: &str, label: String, icon: &str| crate::MenuItem { id: id.into(), label: label.into(), icon: icon.into(), separator: false, chevron: false };
        let line = |mut i: crate::MenuItem| {
            i.separator = true;
            i
        };
        let check = |on: bool| if on { crate::icon::CHECK } else { "" };
        let items = match room {
            Some(r) if r.is_host() => {
                let mut items = vec![item("together:copy", format!("Code {} · Link kopieren", r.code), crate::icon::COPY)];
                items.extend(people(&r).into_iter().map(|(label, icon)| item("together:none", label, icon)));
                items.extend([
                    line(item("together:perm-add", "Mitglieder dürfen Songs hinzufügen".into(), check(r.perms.add))),
                    item("together:perm-control", "… Play/Pause, Skip und Spulen".into(), check(r.perms.control)),
                    item("together:perm-order", "… Warteschlange ordnen und Songs entfernen".into(), check(r.perms.order)),
                    line(item("together:leave", "Beenden".into(), crate::icon::CLOSE)),
                ]);
                items
            }
            Some(r) => {
                let mut may = Vec::new();
                if r.perms.add {
                    may.push("Songs hinzufügen");
                }
                if r.perms.control {
                    may.push("steuern");
                }
                if r.perms.order {
                    may.push("Warteschlange ordnen");
                }
                let mut items: Vec<crate::MenuItem> = people(&r).into_iter().map(|(label, icon)| item("together:none", label, icon)).collect();
                items.extend([
                    line(item(
                        "together:none",
                        if may.is_empty() { "Du darfst nur zuhören".into() } else { format!("Du darfst: {}", may.join(", ")) },
                        crate::icon::CHECK,
                    )),
                    line(item("together:mode-listen", "Selbst mithören (Ton auf diesem Gerät)".into(), check(r.mode == Mode::Listen))),
                    item("together:mode-remote", "Nur Fernbedienung (kein Ton hier)".into(), check(r.mode == Mode::Remote)),
                    line(item("together:leave", "Verlassen".into(), crate::icon::CLOSE)),
                ]);
                items
            }
            None => vec![
                item("together:start", "Raum öffnen (andere hören mit)".into(), crate::icon::GROUP),
                item("together:join", "Mit Code beitreten…".into(), crate::icon::ADD_QUEUE),
                item("together:join-remote", "Als Fernbedienung beitreten…".into(), crate::icon::DEVICES),
            ],
        };
        *self.menu.lock().unwrap() = None;
        self.ui(move |ui| {
            use slint::ComponentHandle;
            let m = ui.global::<crate::Menu>();
            m.set_items(slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(items))));
            m.set_x(x);
            m.set_y(y);
            m.set_open(true);
        });
    }

    pub fn together_action(self: &Arc<Self>, action: &str) {
        self.close_menu();
        match action {
            "start" => self.together_start(),
            "leave" => self.together_leave(),
            "join" | "join-remote" => {
                let remote = action == "join-remote";
                *self.dialog_target.lock().unwrap() = Some(if remote { "together-remote" } else { "together" }.into());
                self.ui(move |ui| {
                    use slint::ComponentHandle;
                    let d = ui.global::<crate::Dialog>();
                    d.set_title(if remote { "Als Fernbedienung beitreten (Code)" } else { "Mit Code beitreten" }.into());
                    d.set_value(Default::default());
                    d.set_confirm_text("Beitreten".into());
                    d.set_open(true);
                });
            }
            "copy" => {
                if let Some(code) = self.room.lock().unwrap().as_ref().map(|r| r.code.clone()) {
                    crate::host::copy_text(&format!("wavely://join/{code}"));
                    self.toast("Einladungslink kopiert", false);
                }
            }
            "mode-listen" => self.together_set_mode(Mode::Listen),
            "mode-remote" => self.together_set_mode(Mode::Remote),
            other => {
                if let Some(which) = other.strip_prefix("perm-") {
                    self.together_set_perm(which);
                }
            }
        }
    }

    pub fn sync_together(self: &Arc<Self>) {
        let active = self.room.lock().unwrap().is_some();
        self.ui(move |ui| {
            use slint::ComponentHandle;
            ui.global::<crate::Nav>().set_together_active(active);
        });
    }

    /// Feedback aus dem Dialog schicken
    pub fn send_feedback(self: &Arc<Self>, kind: String, text: String, contact: String, with_info: bool) {
        if text.trim().is_empty() {
            self.toast("Bitte schreib kurz, worum es geht.", true);
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            match app.account.send_feedback(&kind, &text, &contact, with_info).await {
                Ok(()) => {
                    app.toast("Danke für dein Feedback!", false);
                    app.ui(|ui| {
                        use slint::ComponentHandle;
                        let f = ui.global::<crate::Feedback>();
                        f.set_open(false);
                        f.set_text(Default::default());
                    });
                }
                Err(e) => {
                    let a = app.clone();
                    app.toast_problem_retry("feedback", "Das Feedback konnte nicht gesendet werden", &e, Some(move || {
                        a.send_feedback(kind.clone(), text.clone(), contact.clone(), with_info)
                    }));
                }
            }
        });
    }
}

/// Wer im Raum ist, fürs Raum-Menü: zuerst der Gastgeber, dann die Mitglieder (ohne lange Stille),
/// man selbst mit „(du)“. Liefert (Text, Symbol).
pub fn people(r: &Room) -> Vec<(String, &'static str)> {
    let me = |uid: &str| if uid == r.uid { " (du)" } else { "" };
    let host_name = if r.host_name.is_empty() { "Gastgeber" } else { r.host_name.as_str() };
    let host_me = if r.is_host() { " (du)" } else { "" };
    let mut out = vec![(format!("{host_name}{host_me} · Gastgeber"), crate::icon::SPEAKER)];
    let now = r.server_now();
    let active: Vec<&Member> = r.members.iter().filter(|m| now - m.last_seen < MEMBER_TIMEOUT_MS || m.uid == r.uid).collect();
    if active.is_empty() {
        out.push(("Noch niemand dabei".into(), crate::icon::GROUP));
    }
    for m in active {
        let (what, icon) = match m.mode {
            Mode::Listen => ("hört mit", crate::icon::HEADPHONES),
            Mode::Remote => ("Fernbedienung", crate::icon::DEVICES),
        };
        out.push((format!("{}{} · {what}", m.name, me(&m.uid)), icon));
    }
    out
}

fn parse_members(tree: &Value) -> Vec<Member> {
    let mut members: Vec<Member> = tree
        .as_object()
        .map(|o| {
            o.iter()
                .map(|(uid, m)| Member {
                    uid: uid.clone(),
                    name: m["name"].as_str().unwrap_or("Jemand").to_string(),
                    mode: Mode::parse(m["mode"].as_str().unwrap_or("")),
                    last_seen: m["lastSeen"].as_i64().unwrap_or(0),
                })
                .collect()
        })
        .unwrap_or_default();
    members.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    members
}

/// Befehle aus einem Stream-Ereignis auf `commands` (Pfad "/", "/{uid}" oder "/{uid}/{id}")
pub fn collect_commands(path: &str, data: &Value, patch: bool, out: &mut Vec<(String, String, Value)>) {
    let parts: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
    let mut add = |uid: &str, id: &str, v: &Value| {
        if v.is_object() {
            out.push((uid.to_string(), id.to_string(), v.clone()));
        }
    };
    let each = |v: &Value, f: &mut dyn FnMut(&str, &Value)| {
        if let Some(o) = v.as_object() {
            for (k, v) in o {
                f(k, v);
            }
        }
    };
    match parts.as_slice() {
        [] => each(data, &mut |uid, per_user| {
            // Bei patch auf "/" sind die Schlüssel ggf. "uid/id"
            if let Some((u, id)) = uid.split_once('/') {
                add(u, id, per_user);
            } else {
                each(per_user, &mut |id, v| add(uid, id, v));
            }
        }),
        [uid] => each(data, &mut |id, v| add(uid, id, v)),
        [uid, id] if !patch => add(uid, id, data),
        [uid, id] => {
            // patch innerhalb eines Befehls: ganzen Befehl kennen wir nicht – nur vollständige nehmen
            if data.get("type").is_some() {
                add(uid, id, data)
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn people_list() {
        let now = now_ms() as i64;
        let member = |uid: &str, name: &str, mode: Mode, last_seen: i64| Member { uid: uid.into(), name: name.into(), mode, last_seen };
        let mut r = Room { role: "guest".into(), uid: "me".into(), host_name: "Hanna".into(), ..Default::default() };
        r.members = vec![
            member("a", "Max", Mode::Remote, now),
            member("me", "Sarah", Mode::Listen, now),
            member("old", "Weg", Mode::Listen, now - MEMBER_TIMEOUT_MS - 1),
        ];
        let names: Vec<String> = people(&r).into_iter().map(|(t, _)| t).collect();
        assert_eq!(names, vec!["Hanna · Gastgeber", "Max · Fernbedienung", "Sarah (du) · hört mit"]);
        let host = Room { role: "host".into(), uid: "h".into(), host_name: "Hanna".into(), ..Default::default() };
        let names: Vec<String> = people(&host).into_iter().map(|(t, _)| t).collect();
        assert_eq!(names, vec!["Hanna (du) · Gastgeber", "Noch niemand dabei"]);
    }

    fn state(playing: bool, position: f64, at: i64) -> Value {
        json!({ "track": {"source": "youtube", "id": "x", "duration": 200.0}, "key": "youtube:x", "index": 0, "playing": playing, "position": position, "at": at, "seq": 1 })
    }

    #[test]
    fn expected_runs_only_while_playing() {
        assert_eq!(expected_position(&state(true, 10.0, 1_000), 3_500), 12.5);
        assert_eq!(expected_position(&state(false, 10.0, 1_000), 3_500), 10.0);
        // geplant für später: noch nicht weitergelaufen
        assert_eq!(expected_position(&state(true, 10.0, 5_000), 3_500), 10.0);
        // nicht über das Ende hinaus
        assert_eq!(expected_position(&state(true, 199.0, 0), 10_000), 200.0);
        // lädt gerade: steht
        let mut s = state(true, 3.0, 0);
        s["loading"] = json!(true);
        assert_eq!(expected_position(&s, 5_000), 3.0);
    }

    #[test]
    fn correction_soft_then_seek() {
        assert_eq!(correction(0.01, true), Correction::Rate(1.0));
        match correction(0.2, true) {
            Correction::Rate(r) => assert!(r < 1.0 && r > 0.95, "voraus → langsamer: {r}"),
            c => panic!("{c:?}"),
        }
        match correction(-0.2, true) {
            Correction::Rate(r) => assert!(r > 1.0 && r < 1.05, "hinterher → schneller: {r}"),
            c => panic!("{c:?}"),
        }
        match correction(0.9, true) {
            Correction::Rate(r) => assert!((r - 0.95).abs() < 1e-6, "höchstens 5 %: {r}"),
            c => panic!("{c:?}"),
        }
        assert_eq!(correction(1.2, true), Correction::Seek);
        assert_eq!(correction(-1.2, true), Correction::Seek);
        // ohne Tempo (Spotify): erst ab 1,5 s springen, sonst nichts tun
        assert_eq!(correction(1.2, false), Correction::Rate(1.0));
        assert_eq!(correction(1.6, false), Correction::Seek);
    }

    #[test]
    fn commands_roundtrip_and_rights() {
        let all = [
            Cmd::Play,
            Cmd::Pause,
            Cmd::Seek(12.5),
            Cmd::Next,
            Cmd::Prev,
            Cmd::Jump { index: 3, key: "youtube:a".into() },
            Cmd::Add { tracks: vec![json!({"source": "youtube", "id": "b", "title": "B"})], next: true },
            Cmd::Move { from: 1, to: 4, key: "youtube:c".into() },
            Cmd::Remove { index: 2, key: "youtube:d".into() },
            Cmd::Clear,
        ];
        for c in &all {
            assert_eq!(Cmd::parse(&c.to_json()).as_ref(), Some(c));
        }
        let none = Perms { add: false, control: false, order: false };
        assert!(all.iter().all(|c| !c.allowed(&none)));
        let add = Perms { add: true, control: false, order: false };
        assert!(all.iter().filter(|c| c.allowed(&add)).all(|c| matches!(c, Cmd::Add { .. })));
        let control = Perms { add: false, control: true, order: false };
        assert_eq!(all.iter().filter(|c| c.allowed(&control)).count(), 6);
        let order = Perms { add: false, control: false, order: true };
        assert_eq!(all.iter().filter(|c| c.allowed(&order)).count(), 3);
    }

    #[test]
    fn bad_commands_rejected() {
        assert_eq!(Cmd::parse(&json!({"type": "explode"})), None);
        assert_eq!(Cmd::parse(&json!({"type": "seek", "position": -3})), None);
        assert_eq!(Cmd::parse(&json!({"type": "seek"})), None);
        assert_eq!(Cmd::parse(&json!({"type": "add", "tracks": []})), None);
        assert_eq!(Cmd::parse(&json!({"type": "add", "tracks": [{"title": "ohne id"}]})), None);
        assert_eq!(Cmd::parse(&json!({"type": "jump"})), None);
        // Liste als Objekt mit Zahlen-Schlüsseln (so liefert die Datenbank Listen manchmal)
        let c = Cmd::parse(&json!({"type": "add", "tracks": {"0": {"source": "youtube", "id": "z"}}}));
        assert!(matches!(c, Some(Cmd::Add { tracks, next: false }) if tracks.len() == 1));
    }

    #[test]
    fn perms_defaults_and_json() {
        let d = Perms::default();
        assert!(d.add && !d.control && !d.order);
        assert_eq!(Perms::from_json(&Value::Null), d);
        let p = Perms { add: false, control: true, order: true };
        assert_eq!(Perms::from_json(&p.to_json()), p);
    }

    #[test]
    fn resolve_by_key() {
        let keys: Vec<String> = ["a", "b", "c", "b"].iter().map(|s| s.to_string()).collect();
        assert_eq!(resolve(&keys, 1, "b"), Some(1));
        // verschoben: nächster Treffer
        assert_eq!(resolve(&keys, 2, "b"), Some(1));
        assert_eq!(resolve(&keys, 0, "c"), Some(2));
        assert_eq!(resolve(&keys, 0, "zzz"), None);
        assert_eq!(resolve(&keys, 3, ""), Some(3));
        assert_eq!(resolve(&keys, 9, ""), None);
    }

    #[test]
    fn window_around_current() {
        assert_eq!(queue_window(10, Some(3)), (0, 10));
        assert_eq!(queue_window(1000, Some(500)), (480, 680));
        assert_eq!(queue_window(0, None), (0, 0));
        assert_eq!(queue_window(30, Some(29)), (9, 30));
    }

    #[test]
    fn publish_only_on_real_changes() {
        let track = Track { source: "youtube".into(), id: "x".into(), duration: 200.0, ..Default::default() };
        let snap = Snapshot { track: Some(track.clone()), index: Some(0), playing: true, position: 10.0, loading: false };
        let published = App::state_json(&snap, 1_000, 1);
        // läuft wie erwartet weiter
        let later = Snapshot { position: 12.0, ..snap.clone() };
        assert!(!needs_publish(&published, &later, 3_000));
        // hängt hinterher (Netz hat gestockt)
        let behind = Snapshot { position: 11.5, ..snap.clone() };
        assert!(needs_publish(&published, &behind, 3_000));
        // pausiert
        assert!(needs_publish(&published, &Snapshot { playing: false, ..later.clone() }, 3_000));
        // anderer Song
        let other = Track { id: "y".into(), ..track.clone() };
        assert!(needs_publish(&published, &Snapshot { track: Some(other), ..later.clone() }, 3_000));
        // lädt: einmal melden, dann Ruhe
        let loading = Snapshot { loading: true, position: 0.0, ..snap.clone() };
        assert!(needs_publish(&published, &loading, 3_000));
        let published_loading = App::state_json(&loading, 3_000, 2);
        assert!(!needs_publish(&published_loading, &loading, 9_000));
        assert_eq!(published_loading["playing"], json!(false));
        assert!(needs_publish(&Value::Null, &snap, 0));
    }

    #[test]
    fn commands_from_stream_events() {
        let mut out = Vec::new();
        collect_commands("/", &json!({"u1": {"k1": {"type": "play"}, "k2": {"type": "next"}}, "u2": {"k3": {"type": "pause"}}}), false, &mut out);
        assert_eq!(out.len(), 3);
        out.clear();
        collect_commands("/u1/k9", &json!({"type": "seek", "position": 3}), false, &mut out);
        assert_eq!(out, vec![("u1".into(), "k9".into(), json!({"type": "seek", "position": 3}))]);
        out.clear();
        // gelöschter Befehl
        collect_commands("/u1/k9", &Value::Null, false, &mut out);
        assert!(out.is_empty());
        collect_commands("/u2", &json!({"k4": {"type": "clear"}}), false, &mut out);
        assert_eq!(out[0].1, "k4");
        out.clear();
        collect_commands("/", &json!({"u3/k5": {"type": "prev"}}), true, &mut out);
        assert_eq!(out, vec![("u3".into(), "k5".into(), json!({"type": "prev"}))]);
    }

    #[test]
    fn keys() {
        assert_eq!(key_of(&json!({"source": "soundcloud", "id": 123})), "soundcloud:123");
        assert_eq!(key_of(&json!({"source": "youtube"})), "");
        assert_eq!(normalize_code(" ab-c 12x "), "ABC12X");
        assert_eq!(Mode::parse("remote"), Mode::Remote);
        assert_eq!(Mode::parse("irgendwas"), Mode::Listen);
    }
}
