//! Abgleich zwischen Geräten: Einstellungen, zuletzt gehörter Song („Weiterhören“) und
//! Wochen-Challenges. Das Format ist mit der Android-App abgestimmt (docs/geraete-abgleich.md);
//! Verlauf, Playlists und Punkte gleichen account.rs und points.rs ab.

use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};

use crate::{
    account::{doc_name, to_fields},
    challenges::Week,
    nav::PageKind,
    player::{Repeat, Track},
    store::{now_ms, Settings},
    App,
};

/// Diese Einstellungen gelten auf allen Geräten (Schlüssel wie in settings.json)
const SHARED: [&str; 21] = [
    "theme", "accent", "startView", "autoplay", "syncYouTubeHistory", "playbackRate", "preservePitch", "normalize",
    "hideAiSongs", "smartShuffle", "detectDuplicates", "mergeDuplicates", "homeContinue", "homeMixes", "homeReleases",
    "homeAuto", "homeMoods", "friendsShare", "friendsInvisible", "modules", "listSort",
];
/// So oft wird in der Cloud nach Änderungen anderer Geräte gesehen (eigene gehen sofort hoch)
const LOOK_EVERY: Duration = Duration::from_secs(4 * 60);
/// So oft wird während der Wiedergabe die Stelle hochgeladen
const RESUME_EVERY: Duration = Duration::from_secs(60);
const RESUME_MAX_AGE: u64 = 14 * 24 * 3600 * 1000;
const RESUME_QUEUE: usize = 100;

/// `devices.json`: Stand des Abgleichs auf diesem Gerät
#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
struct Saved {
    /// Konto, zu dem der Stand gehört
    uid: String,
    /// Einstellungen nach dem letzten Abgleich
    known: BTreeMap<String, Value>,
    /// Letzte Änderung je Einstellung (ms)
    changed: BTreeMap<String, u64>,
    /// Hier geändert, aber noch nicht hochgeladen
    pending: Vec<String>,
    /// `syncedAt` des Songs, nach dem zuletzt gefragt wurde
    asked: String,
}

#[derive(Default)]
struct Upload {
    /// Laufender Song beim letzten Hochladen
    song: String,
    at: Option<Instant>,
}

pub struct Devices {
    saved: Mutex<Saved>,
    looked: Mutex<Option<Instant>>,
    upload: Mutex<Upload>,
    asked_at: Mutex<Option<Instant>>,
}

impl Devices {
    pub fn load(store: &crate::store::Store) -> Self {
        Self { saved: Mutex::new(store.read("devices.json")), looked: Default::default(), upload: Default::default(), asked_at: Default::default() }
    }
}

fn testing() -> bool {
    std::env::var_os("WAVELY_TEST_STEPS").is_some()
}

/// Gleicher Wert? Aus der Cloud kommt 1 statt 1.0 zurück.
fn same(a: &Value, b: &Value) -> bool {
    match (a.as_f64(), b.as_f64()) {
        (Some(a), Some(b)) => (a - b).abs() < 1e-6,
        _ => a == b,
    }
}

fn shared_values(settings: &Settings) -> BTreeMap<String, Value> {
    let all = serde_json::to_value(settings).unwrap_or_default();
    SHARED.iter().filter_map(|k| all.get(*k).map(|v| (k.to_string(), v.clone()))).collect()
}

/// Seit dem letzten Abgleich hier geänderte Einstellungen vormerken
fn note_changes(saved: &mut Saved, local: &BTreeMap<String, Value>, now: u64) -> bool {
    let mut any = false;
    for (key, value) in local {
        let Some(known) = saved.known.get(key) else { continue };
        if !same(known, value) {
            saved.known.insert(key.clone(), value.clone());
            saved.changed.insert(key.clone(), now);
            if !saved.pending.contains(key) {
                saved.pending.push(key.clone());
            }
            any = true;
        }
    }
    any
}

/// Stand der Cloud einarbeiten: liefert die Einstellungen, die hier zu ändern sind. Je Schlüssel
/// gewinnt die neueste Änderung; beim ersten Abgleich gewinnt die Cloud, was dort fehlt, wird vorgemerkt.
fn merge(saved: &mut Saved, local: &BTreeMap<String, Value>, cloud: &Value, now: u64) -> Vec<(String, Value)> {
    let mut apply = Vec::new();
    for (key, value) in local {
        let first = !saved.known.contains_key(key);
        let remote = cloud["values"].get(key).filter(|v| !v.is_null());
        let at = cloud["changed"][key].as_u64().unwrap_or(0);
        match remote {
            Some(remote) if first || at > saved.changed.get(key).copied().unwrap_or(0) => {
                saved.pending.retain(|p| p != key);
                saved.changed.insert(key.clone(), at);
                saved.known.insert(key.clone(), remote.clone());
                if !same(remote, value) {
                    apply.push((key.clone(), remote.clone()));
                }
            }
            Some(_) => {}
            None => {
                saved.known.insert(key.clone(), value.clone());
                saved.changed.entry(key.clone()).or_insert(now);
                if !saved.pending.contains(key) {
                    saved.pending.push(key.clone());
                }
            }
        }
    }
    apply
}

/// Einen Wert übernehmen; passt er nicht zum Typ, bleibt die Einstellung, wie sie ist
fn with_value(settings: &Settings, key: &str, value: &Value) -> Option<Settings> {
    let mut all = serde_json::to_value(settings).ok()?;
    all.as_object_mut()?.insert(key.to_string(), value.clone());
    serde_json::from_value(all).ok()
}

/// Warteschlange zum Hochladen: ohne lokale Dateien, höchstens 100 Songs rund um den laufenden.
/// `None`, wenn der laufende Song selbst eine lokale Datei ist.
fn cloud_queue(queue: &[Track], index: usize) -> Option<(Vec<Track>, usize)> {
    let current = queue.get(index).filter(|t| t.source != "local")?;
    let before: Vec<&Track> = queue[..index].iter().filter(|t| t.source != "local").collect();
    let skip = before.len().saturating_sub(RESUME_QUEUE / 5);
    let mut list: Vec<Track> = before[skip..].iter().map(|t| (*t).clone()).collect();
    let at = list.len();
    list.push(current.clone());
    list.extend(queue[index + 1..].iter().filter(|t| t.source != "local").take(RESUME_QUEUE - list.len()).cloned());
    Some((list, at))
}

/// Zuletzt auf einem anderen Gerät gehört
#[derive(Clone)]
struct Offer {
    text: String,
    queue: Vec<Track>,
    index: usize,
    position: f64,
    shuffle: bool,
    repeat: Repeat,
}

impl Offer {
    fn from_doc(doc: &Value, device: &str, now: u64) -> Option<Self> {
        if doc["device"].as_str().is_none_or(|d| d == device) || now.saturating_sub(doc["updatedAt"].as_u64()?) > RESUME_MAX_AGE {
            return None;
        }
        let queue: Vec<Track> = serde_json::from_str(doc["queue"].as_str()?).ok()?;
        let index = doc["index"].as_u64()? as usize;
        let track = queue.get(index)?;
        let position = doc["position"].as_f64().unwrap_or(0.0).max(0.0);
        let place = if doc["platform"] == "android" { "Am Handy" } else { "Am anderen PC" };
        let text = format!("{place} gehört: {} · {}", track.title, crate::format_time(position));
        let repeat = serde_json::from_value(doc["repeat"].clone()).unwrap_or_default();
        Some(Self { text, index, position, shuffle: doc["shuffle"].as_bool().unwrap_or(false), repeat, queue })
    }
}

/// Fortschritt beider Seiten vereinigen: (Stand für hier, was in der Cloud fehlt)
fn merge_week(local: &Week, cloud: &Week) -> (Week, BTreeMap<String, Vec<String>>) {
    let mut merged = Week { chosen: if cloud.chosen.is_empty() { local.chosen.clone() } else { cloud.chosen.clone() }, ..local.clone() };
    for (kind, keys) in &cloud.progress {
        let mine = merged.progress.entry(kind.clone()).or_default();
        for key in keys {
            if !mine.contains(key) {
                mine.push(key.clone());
            }
        }
    }
    let mut missing = BTreeMap::new();
    for (kind, keys) in &local.progress {
        let there = cloud.progress.get(kind);
        let new: Vec<String> = keys.iter().filter(|k| there.is_none_or(|t| !t.contains(k))).cloned().collect();
        if !new.is_empty() {
            missing.insert(kind.clone(), new);
        }
    }
    (merged, missing)
}

impl App {
    /// Aus dem Abgleich (jede Minute)
    pub async fn devices_sync(self: &Arc<Self>) -> Result<(), String> {
        if testing() {
            return Ok(());
        }
        let Some(session) = self.account.logged_in() else { return Ok(()) };
        let local = shared_values(&self.settings.lock().unwrap());
        let pending = {
            let mut saved = self.devices.saved.lock().unwrap();
            if saved.uid != session.uid {
                *saved = Saved { uid: session.uid.clone(), ..Default::default() };
                *self.devices.looked.lock().unwrap() = None;
            }
            // Gleich speichern: Ohne Internet zählt trotzdem der Zeitpunkt der Änderung
            if note_changes(&mut saved, &local, now_ms()) {
                self.store.write("devices.json", &*saved);
            }
            !saved.pending.is_empty()
        };
        if !pending && self.devices.looked.lock().unwrap().is_some_and(|t| t.elapsed() < LOOK_EVERY) {
            return Ok(());
        }
        self.settings_sync(&session.uid, &session.device, local).await?;
        self.challenges_sync(&session.uid).await?;
        *self.devices.looked.lock().unwrap() = Some(Instant::now());
        Ok(())
    }

    async fn settings_sync(self: &Arc<Self>, uid: &str, device: &str, local: BTreeMap<String, Value>) -> Result<(), String> {
        let path = format!("users/{uid}/state/settings");
        let cloud = self.account.get_doc(&path).await?.unwrap_or_default();
        let (apply, upload) = {
            let mut saved = self.devices.saved.lock().unwrap();
            if saved.uid != uid {
                return Ok(());
            }
            let apply = merge(&mut saved, &local, &cloud, now_ms());
            let upload: Vec<(String, Value, u64)> = saved
                .pending
                .iter()
                .filter_map(|k| Some((k.clone(), saved.known.get(k)?.clone(), saved.changed.get(k).copied()?)))
                .collect();
            (apply, upload)
        };
        self.settings_apply(&local, apply);
        if !upload.is_empty() {
            let (mut values, mut changed, mut mask) = (Map::new(), Map::new(), vec!["device".to_string()]);
            for (key, value, at) in &upload {
                values.insert(key.clone(), value.clone());
                changed.insert(key.clone(), json!(at));
                mask.push(format!("values.{key}"));
                mask.push(format!("changed.{key}"));
            }
            let data = json!({ "values": values, "changed": changed, "device": device });
            self.account
                .commit(vec![json!({
                    "update": { "name": doc_name(&path), "fields": to_fields(&data) },
                    "updateMask": { "fieldPaths": mask },
                    "updateTransforms": [{ "fieldPath": "syncedAt", "setToServerValue": "REQUEST_TIME" }]
                })])
                .await?;
        }
        let mut saved = self.devices.saved.lock().unwrap();
        // Inzwischen noch einmal geändert: bleibt vorgemerkt
        let done: Vec<String> = upload.iter().filter(|(k, _, at)| saved.changed.get(k) == Some(at)).map(|(k, _, _)| k.clone()).collect();
        saved.pending.retain(|k| !done.contains(k));
        self.store.write("devices.json", &*saved);
        Ok(())
    }

    /// Einstellungen eines anderen Geräts übernehmen und gleich anwenden
    fn settings_apply(self: &Arc<Self>, before: &BTreeMap<String, Value>, apply: Vec<(String, Value)>) {
        let mut keys = Vec::new();
        {
            let mut settings = self.settings.lock().unwrap();
            let now = shared_values(&settings);
            for (key, value) in apply {
                // Gerade eben hier geändert: Das gilt und geht beim nächsten Mal hoch
                if !now.get(&key).zip(before.get(&key)).is_some_and(|(a, b)| same(a, b)) {
                    continue;
                }
                if let Some(new) = with_value(&settings, &key, &value) {
                    *settings = new;
                    keys.push(key);
                }
            }
        }
        if keys.is_empty() {
            return;
        }
        let app = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            let has = |names: &[&str]| keys.iter().any(|k| names.contains(&k.as_str()));
            app.save_settings();
            app.apply_appearance();
            app.apply_sound();
            if has(&["modules"]) {
                app.apply_modules();
            }
            if has(&["hideAiSongs"]) {
                *app.charts.lock().unwrap() = None;
                app.charts_loading.store(false, std::sync::atomic::Ordering::SeqCst);
                app.home.mixes.lock().unwrap().day.clear();
            }
            if has(&["friendsShare", "friendsInvisible", "modules"]) {
                let a = app.clone();
                app.rt.spawn(async move { a.friends_write_activity(true).await });
            }
            app.settings_changed();
            app.refresh_if_showing(|p| matches!(p, PageKind::Home));
        });
    }

    async fn challenges_sync(self: &Arc<Self>, uid: &str) -> Result<(), String> {
        if !self.points_on() {
            return Ok(());
        }
        let local = self.challenge_week();
        let path = format!("users/{uid}/state/challenges-{}", local.week_key);
        let Some(cloud) = self.account.get_doc(&path).await? else {
            let data = serde_json::to_value(&local).unwrap_or_default();
            let write = json!({
                "update": { "name": doc_name(&path), "fields": to_fields(&data) },
                "updateTransforms": [{ "fieldPath": "syncedAt", "setToServerValue": "REQUEST_TIME" }],
                // War ein anderes Gerät schneller, gilt dessen Auswahl (beim nächsten Abgleich)
                "currentDocument": { "exists": false }
            });
            return self.account.commit(vec![write]).await;
        };
        let cloud: Week = serde_json::from_value(cloud).unwrap_or_default();
        let (merged, missing) = merge_week(&local, &cloud);
        self.challenge_take(merged);
        if missing.is_empty() {
            return Ok(());
        }
        let mut transforms: Vec<Value> = missing
            .iter()
            .map(|(kind, keys)| {
                let values: Vec<Value> = keys.iter().map(|k| json!({ "stringValue": k })).collect();
                json!({ "fieldPath": format!("progress.{kind}"), "appendMissingElements": { "values": values } })
            })
            .collect();
        transforms.push(json!({ "fieldPath": "syncedAt", "setToServerValue": "REQUEST_TIME" }));
        self.account.commit(vec![json!({ "transform": { "document": doc_name(&path), "fieldTransforms": transforms } })]).await
    }

    // --- Weiterhören ----------------------------------------------------------------

    /// Während der Wiedergabe: bei neuem Song und jede Minute die Stelle hochladen
    pub fn resume_progress(self: &Arc<Self>, position: f64) {
        if position < 5.0 || testing() || self.account.logged_in().is_none() {
            return;
        }
        let song = self.state.lock().unwrap().current().map(|t| format!("{}:{}", t.source, t.id)).unwrap_or_default();
        {
            let mut up = self.devices.upload.lock().unwrap();
            if up.song == song && up.at.is_some_and(|t| t.elapsed() < RESUME_EVERY) {
                return;
            }
            *up = Upload { song, at: Some(Instant::now()) };
        }
        let app = self.clone();
        self.rt.spawn(async move { app.resume_upload(true).await });
    }

    /// Pause: genaue Stelle hochladen (nur wenn dieser Song hier wirklich lief)
    pub fn resume_paused(self: &Arc<Self>) {
        if self.resume_heard() {
            // Nur einmal je Pause: Danach hört vielleicht das andere Gerät weiter
            self.devices.upload.lock().unwrap().at = None;
            let app = self.clone();
            self.rt.spawn(async move { app.resume_upload(false).await });
        }
    }

    /// Läuft der aktuelle Song auf diesem Gerät (nicht nur wiederhergestellt oder pausiert)?
    pub fn resume_heard(&self) -> bool {
        let song = self.state.lock().unwrap().current().map(|t| format!("{}:{}", t.source, t.id));
        let up = self.devices.upload.lock().unwrap();
        up.at.is_some() && song.is_some_and(|s| s == up.song)
    }

    pub async fn resume_upload(self: &Arc<Self>, playing: bool) {
        // Die Musik des Rückblicks ist nichts zum Weiterhören
        if testing() || self.story_snapshot().is_some() {
            return;
        }
        let Some(session) = self.account.logged_in() else { return };
        let data = {
            let s = self.state.lock().unwrap();
            let Some((queue, index)) = s.index.and_then(|i| cloud_queue(&s.queue, i)) else { return };
            json!({
                "device": session.device,
                "deviceName": "PC",
                "platform": "windows",
                "track": queue[index],
                "position": s.position.floor(),
                "playing": playing,
                "queue": serde_json::to_string(&queue).unwrap_or_default(),
                "index": index,
                "shuffle": s.shuffle,
                "repeat": s.repeat,
                "updatedAt": now_ms(),
            })
        };
        let write = json!({
            "update": { "name": doc_name(&format!("users/{}/state/resume", session.uid)), "fields": to_fields(&data) },
            "updateTransforms": [{ "fieldPath": "syncedAt", "setToServerValue": "REQUEST_TIME" }]
        });
        if let Err(e) = self.account.commit(vec![write]).await {
            eprintln!("[weiterhören] nicht hochgeladen: {e}");
        }
    }

    /// Beim Start und wenn das Fenster wieder in den Vordergrund kommt: Wurde zuletzt auf einem
    /// anderen Gerät gehört, danach fragen
    pub fn resume_check(self: &Arc<Self>) {
        if testing() || !self.resume_possible() {
            return;
        }
        let Some(session) = self.account.logged_in() else { return };
        {
            let mut at = self.devices.asked_at.lock().unwrap();
            if at.is_some_and(|t| t.elapsed() < Duration::from_secs(60)) {
                return;
            }
            *at = Some(Instant::now());
        }
        let app = self.clone();
        self.rt.spawn(async move {
            let Ok(Some(doc)) = app.account.get_doc(&format!("users/{}/state/resume", session.uid)).await else { return };
            let Some(offer) = Offer::from_doc(&doc, &session.device, now_ms()) else { return };
            let stamp = doc["syncedAt"].as_str().unwrap_or_default().to_string();
            {
                let mut saved = app.devices.saved.lock().unwrap();
                if saved.asked == stamp {
                    return;
                }
                saved.asked = stamp;
                app.store.write("devices.json", &*saved);
            }
            if app.resume_possible() {
                app.resume_ask(offer);
            }
        });
    }

    /// Nicht stören, wenn hier schon etwas läuft oder gemeinsam gehört wird
    fn resume_possible(&self) -> bool {
        let s = self.state.lock().unwrap();
        let busy = s.playing || s.loading;
        drop(s);
        !busy && self.story_snapshot().is_none() && self.room.lock().unwrap().is_none()
    }

    fn resume_ask(self: &Arc<Self>, offer: Offer) {
        let app = self.clone();
        let text = offer.text.clone();
        self.toast_offer(&text, "Weiterhören", move || app.resume_take(offer.clone()));
    }

    fn resume_take(self: &Arc<Self>, offer: Offer) {
        if self.room.lock().unwrap().is_some() {
            return;
        }
        *self.home.context.lock().unwrap() = None;
        {
            let mut s = self.state.lock().unwrap();
            s.original = offer.queue.clone();
            s.queue = offer.queue;
            s.index = Some(offer.index);
            s.position = offer.position;
            s.auto_from = None;
            s.shuffle = offer.shuffle;
            s.repeat = offer.repeat;
        }
        // Erst laden (schließt den bisherigen Song ab), dann die neue Liste zeigen
        self.load(offer.index, offer.position);
        self.sync_queue();
    }

    /// Nur für automatische Tests („resume-demo“): Frage mit Beispieldaten zeigen
    pub fn resume_demo(self: &Arc<Self>) {
        let song = |id: &str, title: &str| Track { source: "youtube".into(), id: id.into(), title: title.into(), duration: 249.0, ..Default::default() };
        let queue = serde_json::to_string(&[song("dQw4w9WgXcQ", "Davor"), song("x9xQZQn-3ok", "Not Afraid"), song("4D7u5KF7SP8", "Danach")]).unwrap_or_default();
        let doc = json!({ "device": "handy", "platform": "android", "position": 60, "index": 1, "queue": queue, "repeat": "all", "updatedAt": now_ms() });
        if let Some(offer) = Offer::from_doc(&doc, "pc", now_ms()) {
            self.resume_ask(offer);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track(source: &str, id: usize) -> Track {
        Track { source: source.into(), id: id.to_string(), title: format!("Song {id}"), ..Default::default() }
    }

    #[test]
    fn every_shared_setting_exists() {
        assert_eq!(shared_values(&Settings::default()).len(), SHARED.len());
    }

    #[test]
    fn first_sync_takes_the_cloud_and_uploads_the_rest() {
        let local = shared_values(&Settings::default());
        let mut saved = Saved::default();
        let cloud = json!({ "values": { "accent": "#00ff00", "playbackRate": 1 }, "changed": { "accent": 50, "playbackRate": 50 } });
        let apply = merge(&mut saved, &local, &cloud, 100);
        assert_eq!(apply, vec![("accent".to_string(), json!("#00ff00"))]);
        assert_eq!(saved.pending.len(), SHARED.len() - 2);
        assert!(!saved.pending.contains(&"accent".to_string()));
    }

    #[test]
    fn newest_change_wins_per_setting() {
        let mut settings = Settings::default();
        let mut saved = Saved { known: shared_values(&settings), ..Default::default() };
        settings.accent = "#111111".into();
        settings.autoplay = !settings.autoplay;
        let local = shared_values(&settings);
        assert!(note_changes(&mut saved, &local, 100));
        assert!(!note_changes(&mut saved, &local, 200));
        // Akzentfarbe woanders später geändert, Autoplay früher
        let mut cloud = json!({ "values": local, "changed": { "accent": 150, "autoplay": 50 } });
        cloud["values"]["accent"] = json!("#222222");
        cloud["values"]["autoplay"] = json!(!settings.autoplay);
        let apply = merge(&mut saved, &local, &cloud, 300);
        assert_eq!(apply, vec![("accent".to_string(), json!("#222222"))]);
        assert_eq!(saved.pending, vec!["autoplay".to_string()]);
    }

    #[test]
    fn unusable_values_change_nothing() {
        let settings = Settings::default();
        assert!(with_value(&settings, "autoplay", &json!("quatsch")).is_none());
        let new = with_value(&settings, "modules", &json!({ "spotify": false, "kommtNoch": true })).unwrap();
        assert!(!new.module_on("spotify") && new.modules.contains_key("kommtNoch"));
    }

    #[test]
    fn queue_without_local_files() {
        let mut queue: Vec<Track> = (0..300).map(|i| track("youtube", i)).collect();
        queue[149] = track("local", 149);
        let (list, index) = cloud_queue(&queue, 150).unwrap();
        assert_eq!((list.len(), index, list[index].id.as_str()), (100, 20, "150"));
        assert!(list.iter().all(|t| t.source != "local"));
        assert!(cloud_queue(&queue, 149).is_none());
        assert_eq!(cloud_queue(&queue[..1], 0).unwrap().0.len(), 1);
    }

    #[test]
    fn asks_only_about_other_recent_devices() {
        let queue = serde_json::to_string(&[track("youtube", 1), track("youtube", 2)]).unwrap();
        let doc = json!({ "device": "a", "platform": "android", "position": 188, "index": 1, "queue": queue, "repeat": "one", "updatedAt": 1000 });
        let offer = Offer::from_doc(&doc, "b", 2000).unwrap();
        assert_eq!(offer.text, "Am Handy gehört: Song 2 · 3:08");
        assert!(offer.repeat == Repeat::One && offer.index == 1);
        assert!(Offer::from_doc(&doc, "a", 2000).is_none());
        assert!(Offer::from_doc(&doc, "b", 2000 + RESUME_MAX_AGE).is_none());
        let mut broken = doc.clone();
        broken["index"] = json!(7);
        assert!(Offer::from_doc(&broken, "b", 2000).is_none());
    }

    #[test]
    fn weeks_are_united() {
        let week = |chosen: &str, keys: &[&str]| Week {
            week_key: 1,
            chosen: vec![chosen.into()],
            progress: [("days".to_string(), keys.iter().map(|k| k.to_string()).collect())].into(),
        };
        let (merged, missing) = merge_week(&week("x", &["1", "2"]), &week("y", &["2", "3"]));
        assert_eq!(merged.chosen, vec!["y"]);
        assert_eq!(merged.progress["days"], vec!["1", "2", "3"]);
        assert_eq!(missing["days"], vec!["1"]);
    }
}
