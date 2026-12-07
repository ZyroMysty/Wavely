//! Firebase Realtime Database über REST (für „Zusammen hören“):
//! Schreiben/Lesen mit `?auth=<ID-Token>`, Zuhören als Server-Sent-Events-Stream
//! (`Accept: text/event-stream`, Ereignisse `put`/`patch`), Uhrzeitabgleich mit dem Server
//! über einen `{".sv":"timestamp"}`-Schreibvorgang.
//!
//! Adresse: Standard-Datenbank des Projekts in der Region europe-west1 (Belgien). Zum Testen
//! (Emulator) lässt sie sich mit `WAVELY_RTDB_URL` (und `WAVELY_RTDB_NS`) umstellen.

use std::{
    sync::{Arc, OnceLock},
    time::{Duration, Instant},
};

use serde_json::{json, Map, Value};

use crate::{store::now_ms, App};

pub const DEFAULT_URL: &str = "https://wavely-cf217-default-rtdb.europe-west1.firebasedatabase.app";

fn base_url() -> String {
    std::env::var("WAVELY_RTDB_URL").ok().filter(|u| !u.is_empty()).unwrap_or_else(|| DEFAULT_URL.to_string())
}

/// Adresse eines Knotens (`path` ohne führenden Schrägstrich)
pub fn url(path: &str, token: &str) -> String {
    let mut u = format!("{}/{}.json?auth={}", base_url().trim_end_matches('/'), path.trim_matches('/'), token);
    if let Ok(ns) = std::env::var("WAVELY_RTDB_NS") {
        u.push_str("&ns=");
        u.push_str(&ns);
    }
    u
}

fn client() -> &'static reqwest::Client {
    static C: OnceLock<reqwest::Client> = OnceLock::new();
    C.get_or_init(|| reqwest::Client::builder().timeout(Duration::from_secs(15)).build().unwrap_or_default())
}

/// Ohne Gesamt-Zeitlimit (der Stream bleibt offen)
fn stream_client() -> &'static reqwest::Client {
    static C: OnceLock<reqwest::Client> = OnceLock::new();
    C.get_or_init(|| reqwest::Client::builder().connect_timeout(Duration::from_secs(15)).build().unwrap_or_default())
}

/// Fehlermeldung der Datenbank in einen verständlichen Satz
fn error_text(status: reqwest::StatusCode, body: &str) -> String {
    let detail = serde_json::from_str::<Value>(body).ok().and_then(|v| v["error"].as_str().map(str::to_string)).unwrap_or_default();
    match status.as_u16() {
        401 | 403 => "Firebase verweigert den Zugriff (Realtime Database: Regeln eingefügt?)".into(),
        404 => "Die Realtime Database ist nicht eingerichtet".into(),
        423 => "Die Realtime Database ist gesperrt".into(),
        _ if detail.is_empty() => format!("Realtime Database: Fehler {}", status.as_u16()),
        _ => format!("Realtime Database: {detail}"),
    }
}

async fn request(app: &Arc<App>, method: reqwest::Method, path: &str, body: Option<&Value>) -> Result<Value, String> {
    let token = app.account.id_token().await?;
    let mut r = client().request(method, url(path, &token));
    if let Some(b) = body {
        r = r.json(b);
    }
    let response = r.send().await.map_err(|_| "Keine Verbindung".to_string())?;
    let status = response.status();
    let text = response.text().await.unwrap_or_default();
    if !status.is_success() {
        return Err(error_text(status, &text));
    }
    Ok(serde_json::from_str(&text).unwrap_or(Value::Null))
}

pub async fn get(app: &Arc<App>, path: &str) -> Result<Value, String> {
    request(app, reqwest::Method::GET, path, None).await
}

pub async fn put(app: &Arc<App>, path: &str, value: &Value) -> Result<Value, String> {
    request(app, reqwest::Method::PUT, path, Some(value)).await
}

pub async fn patch(app: &Arc<App>, path: &str, value: &Value) -> Result<Value, String> {
    request(app, reqwest::Method::PATCH, path, Some(value)).await
}

/// Neuer Eintrag mit eindeutigem Schlüssel (`push`)
pub async fn push(app: &Arc<App>, path: &str, value: &Value) -> Result<String, String> {
    let v = request(app, reqwest::Method::POST, path, Some(value)).await?;
    Ok(v["name"].as_str().unwrap_or_default().to_string())
}

pub async fn delete(app: &Arc<App>, path: &str) -> Result<(), String> {
    request(app, reqwest::Method::DELETE, path, None).await.map(|_| ())
}

/// Platzhalter: der Server setzt seine Uhrzeit ein
pub fn server_timestamp() -> Value {
    json!({ ".sv": "timestamp" })
}

/// Abstand Server-Uhr minus eigene Uhr (ms): einige Male die Server-Zeit schreiben lassen und die
/// Messung mit der kürzesten Laufzeit nehmen (Mitte zwischen Senden und Antwort).
pub async fn server_offset(app: &Arc<App>, uid: &str) -> Result<i64, String> {
    let path = format!("clock/{uid}");
    let mut samples = Vec::new();
    for _ in 0..4 {
        let sent = now_ms();
        let value = put(app, &path, &server_timestamp()).await?;
        let received = now_ms();
        let server = match value.as_i64() {
            Some(s) => s,
            // Falls die Antwort den Platzhalter nicht auflöst: nachlesen (ungenauer)
            None => get(app, &path).await?.as_i64().ok_or("Server-Zeit fehlt")?,
        };
        samples.push((received.saturating_sub(sent), offset_from(sent, received, server)));
    }
    best_offset(&samples).ok_or_else(|| "Server-Zeit fehlt".to_string())
}

/// Abstand aus einer Messung: Server-Zeit gegen die Mitte zwischen Senden und Empfangen
pub fn offset_from(sent: u64, received: u64, server: i64) -> i64 {
    server - ((sent + received) / 2) as i64
}

/// Messung mit der kürzesten Laufzeit (am wenigsten Unsicherheit)
pub fn best_offset(samples: &[(u64, i64)]) -> Option<i64> {
    samples.iter().min_by_key(|(rtt, _)| *rtt).map(|(_, o)| *o)
}

// --- Stream (Server-Sent Events) ------------------------------------------------------

/// Zerlegt den Datenstrom in Ereignisse (`event:` + `data:`, getrennt durch Leerzeile)
#[derive(Default)]
pub struct SseParser {
    buf: Vec<u8>,
}

impl SseParser {
    pub fn feed(&mut self, chunk: &[u8]) -> Vec<(String, String)> {
        self.buf.extend(chunk.iter().filter(|b| **b != b'\r'));
        let mut events = Vec::new();
        while let Some(end) = self.buf.windows(2).position(|w| w == b"\n\n") {
            let block: Vec<u8> = self.buf.drain(..end + 2).collect();
            let text = String::from_utf8_lossy(&block[..end]);
            let mut event = String::new();
            let mut data = String::new();
            for line in text.lines() {
                if let Some(v) = line.strip_prefix("event:") {
                    event = v.trim().to_string();
                } else if let Some(v) = line.strip_prefix("data:") {
                    if !data.is_empty() {
                        data.push('\n');
                    }
                    data.push_str(v.strip_prefix(' ').unwrap_or(v));
                }
            }
            if !event.is_empty() || !data.is_empty() {
                events.push((event, data));
            }
        }
        events
    }
}

/// Was der Stream meldet
#[derive(Debug, Clone, PartialEq)]
pub enum StreamEvent {
    /// Verbunden: gleich folgt ein `put` auf "/" mit dem ganzen Stand
    Connected,
    Put { path: String, data: Value },
    Patch { path: String, data: Value },
    /// Verbindung weg (wird neu aufgebaut)
    Lost(String),
    /// Zugriff verweigert (Regeln) – wird ebenfalls weiter versucht, aber seltener
    Denied(String),
}

/// Ein Ereignis aus dem Stream deuten (`None` bei keep-alive und Unbekanntem)
pub fn parse_event(event: &str, data: &str) -> Option<StreamEvent> {
    match event {
        "put" | "patch" => {
            let v: Value = serde_json::from_str(data).ok()?;
            let path = v["path"].as_str().unwrap_or("/").to_string();
            let data = v.get("data").cloned().unwrap_or(Value::Null);
            Some(if event == "put" { StreamEvent::Put { path, data } } else { StreamEvent::Patch { path, data } })
        }
        "cancel" => Some(StreamEvent::Denied(data.trim_matches('"').to_string())),
        "auth_revoked" => Some(StreamEvent::Lost("Anmeldung abgelaufen".into())),
        _ => None,
    }
}

/// Einem Knoten zuhören, bis `alive()` falsch wird; bricht die Verbindung ab, wird automatisch
/// neu verbunden (mit wachsender Pause, höchstens 15 s). Nach jedem Neuverbinden kommt der ganze
/// Stand erneut als `put` auf "/".
pub async fn listen(app: Arc<App>, path: String, alive: impl Fn() -> bool, mut on: impl FnMut(StreamEvent)) {
    let mut backoff = 1u64;
    while alive() {
        let denied = match listen_once(&app, &path, &alive, &mut on).await {
            Ok(()) => return,
            Err(StreamEvent::Denied(m)) => {
                on(StreamEvent::Denied(m));
                true
            }
            Err(e) => {
                on(e);
                false
            }
        };
        // Pause in kleinen Schritten, damit Verlassen sofort greift
        let wait = if denied { 15 } else { backoff };
        for _ in 0..wait * 4 {
            if !alive() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
        backoff = (backoff * 2).min(15);
    }
}

async fn listen_once(app: &Arc<App>, path: &str, alive: &impl Fn() -> bool, on: &mut impl FnMut(StreamEvent)) -> Result<(), StreamEvent> {
    let token = app.account.id_token().await.map_err(StreamEvent::Lost)?;
    let mut response = stream_client()
        .get(url(path, &token))
        .header("Accept", "text/event-stream")
        .send()
        .await
        .map_err(|_| StreamEvent::Lost("Keine Verbindung".into()))?;
    let status = response.status();
    if !status.is_success() {
        let text = response.text().await.unwrap_or_default();
        let message = error_text(status, &text);
        return Err(if matches!(status.as_u16(), 401 | 403) { StreamEvent::Denied(message) } else { StreamEvent::Lost(message) });
    }
    on(StreamEvent::Connected);
    let mut parser = SseParser::default();
    let mut last_data = Instant::now();
    loop {
        if !alive() {
            return Ok(());
        }
        // Kurz warten, damit `alive` regelmäßig geprüft wird; Firebase schickt etwa alle 30 s
        // ein keep-alive – kommt 75 s gar nichts, ist die Verbindung tot
        match tokio::time::timeout(Duration::from_millis(500), response.chunk()).await {
            Err(_) => {
                if last_data.elapsed() > Duration::from_secs(75) {
                    return Err(StreamEvent::Lost("Keine Antwort mehr".into()));
                }
            }
            Ok(Err(_)) | Ok(Ok(None)) => return Err(StreamEvent::Lost("Verbindung getrennt".into())),
            Ok(Ok(Some(bytes))) => {
                last_data = Instant::now();
                for (event, data) in parser.feed(&bytes) {
                    match parse_event(&event, &data) {
                        Some(e @ (StreamEvent::Denied(_) | StreamEvent::Lost(_))) => return Err(e),
                        Some(e) => on(e),
                        None => {}
                    }
                }
            }
        }
    }
}

// --- Lokale Kopie eines Knotens ---------------------------------------------------------

/// Ereignis auf die lokale Kopie anwenden (`put` ersetzt den Knoten unter `path`, `patch` setzt
/// die genannten Kinder; `null` löscht)
pub fn apply(tree: &mut Value, event: &StreamEvent) {
    match event {
        StreamEvent::Put { path, data } => set_at(tree, &segments(path), data.clone()),
        StreamEvent::Patch { path, data } => {
            let base = segments(path);
            if let Some(obj) = data.as_object() {
                for (key, value) in obj {
                    let mut p = base.clone();
                    p.extend(segments(key));
                    set_at(tree, &p, value.clone());
                }
            }
        }
        _ => {}
    }
}

fn segments(path: &str) -> Vec<String> {
    path.split('/').filter(|s| !s.is_empty()).map(str::to_string).collect()
}

fn set_at(tree: &mut Value, path: &[String], data: Value) {
    let Some((first, rest)) = path.split_first() else {
        *tree = data;
        return;
    };
    // Listen speichert die Datenbank als Objekte mit Zahlen-Schlüsseln
    if let Value::Array(items) = tree {
        let map: Map<String, Value> = items.drain(..).enumerate().filter(|(_, v)| !v.is_null()).map(|(i, v)| (i.to_string(), v)).collect();
        *tree = Value::Object(map);
    }
    if !tree.is_object() {
        if data.is_null() {
            return;
        }
        *tree = Value::Object(Map::new());
    }
    let obj = tree.as_object_mut().unwrap();
    if rest.is_empty() {
        if data.is_null() {
            obj.remove(first);
        } else {
            obj.insert(first.clone(), data);
        }
        return;
    }
    if data.is_null() && !obj.contains_key(first) {
        return;
    }
    let child = obj.entry(first.clone()).or_insert(Value::Null);
    set_at(child, rest, data);
    // Leere Knoten gibt es in der Datenbank nicht
    if child.is_null() || child.as_object().is_some_and(|o| o.is_empty()) {
        obj.remove(first);
    }
}

/// Liste aus der Datenbank (Array oder Objekt mit Zahlen-Schlüsseln, in Zahlen-Reihenfolge)
pub fn as_list(v: &Value) -> Vec<Value> {
    match v {
        Value::Array(items) => items.iter().filter(|v| !v.is_null()).cloned().collect(),
        Value::Object(obj) => {
            let mut items: Vec<(u64, &Value)> = obj.iter().filter_map(|(k, v)| k.parse().ok().map(|i| (i, v))).collect();
            items.sort_by_key(|(i, _)| *i);
            items.into_iter().map(|(_, v)| v.clone()).collect()
        }
        _ => Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sse_split_over_chunks() {
        let mut p = SseParser::default();
        assert!(p.feed(b"event: put\ndata: {\"path\":\"/\",").is_empty());
        let events = p.feed(b"\"data\":{\"a\":1}}\n\nevent: keep-alive\ndata: null\n\n");
        assert_eq!(events.len(), 2);
        assert_eq!(events[0].0, "put");
        assert_eq!(parse_event(&events[0].0, &events[0].1), Some(StreamEvent::Put { path: "/".into(), data: json!({"a": 1}) }));
        assert_eq!(parse_event(&events[1].0, &events[1].1), None);
    }

    #[test]
    fn sse_crlf_and_utf8_split() {
        let mut p = SseParser::default();
        let text = "event: put\r\ndata: {\"path\":\"/n\",\"data\":\"Größe\"}\r\n\r\n".as_bytes();
        // mitten im „ö“ trennen
        let cut = text.iter().position(|b| *b == 0xC3).unwrap() + 1;
        assert!(p.feed(&text[..cut]).is_empty());
        let events = p.feed(&text[cut..]);
        assert_eq!(parse_event(&events[0].0, &events[0].1), Some(StreamEvent::Put { path: "/n".into(), data: json!("Größe") }));
    }

    #[test]
    fn cancel_and_revoked() {
        assert!(matches!(parse_event("cancel", "\"Permission denied\""), Some(StreamEvent::Denied(m)) if m == "Permission denied"));
        assert!(matches!(parse_event("auth_revoked", "\"token expired\""), Some(StreamEvent::Lost(_))));
    }

    #[test]
    fn apply_put_patch_delete() {
        let mut t = Value::Null;
        apply(&mut t, &StreamEvent::Put { path: "/".into(), data: json!({"state": {"playing": true}, "members": {"u1": {"name": "A"}}}) });
        apply(&mut t, &StreamEvent::Put { path: "/members/u2".into(), data: json!({"name": "B"}) });
        apply(&mut t, &StreamEvent::Patch { path: "/state".into(), data: json!({"playing": false, "position": 3}) });
        assert_eq!(t["state"], json!({"playing": false, "position": 3}));
        apply(&mut t, &StreamEvent::Put { path: "/members/u1".into(), data: Value::Null });
        assert_eq!(t["members"], json!({"u2": {"name": "B"}}));
        apply(&mut t, &StreamEvent::Put { path: "/members/u2".into(), data: Value::Null });
        assert!(t.get("members").is_none(), "leere Knoten verschwinden");
        // Löschen von etwas, das es nicht gibt, legt nichts an
        apply(&mut t, &StreamEvent::Put { path: "/commands/x/y".into(), data: Value::Null });
        assert!(t.get("commands").is_none());
        apply(&mut t, &StreamEvent::Put { path: "/".into(), data: Value::Null });
        assert!(t.is_null());
    }

    #[test]
    fn apply_into_array_and_list() {
        let mut t = json!({"queue": ["a", "b"]});
        apply(&mut t, &StreamEvent::Put { path: "/queue/2".into(), data: json!("c") });
        assert_eq!(as_list(&t["queue"]), vec![json!("a"), json!("b"), json!("c")]);
        let mut t = json!({"q": {"10": "k", "2": "c"}});
        apply(&mut t, &StreamEvent::Patch { path: "/".into(), data: json!({"q/0": "a"}) });
        assert_eq!(as_list(&t["q"]), vec![json!("a"), json!("c"), json!("k")]);
    }

    #[test]
    fn clock_offset() {
        // Server 1000 ms voraus, Hin und Zurück je 50 ms
        assert_eq!(offset_from(10_000, 10_100, 11_050), 1000);
        // kürzeste Laufzeit gewinnt
        assert_eq!(best_offset(&[(300, 1200), (40, 990), (120, 1050)]), Some(990));
        assert_eq!(best_offset(&[]), None);
    }

    #[test]
    fn url_has_auth() {
        let u = url("/rooms/ABC/", "tok");
        assert!(u.ends_with("/rooms/ABC.json?auth=tok") || u.contains("/rooms/ABC.json?auth=tok&ns="));
    }
}
