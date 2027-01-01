//! Wavely-Playlists: Songs aus allen Quellen gemischt (gleiches Format wie playlists.svelte.js,
//! gespeichert als playlists.json). Jede Playlist und jeder Eintrag hat eine eindeutige ID.
//!
//! Gemeinsame Playlists (`shared` gesetzt) liegen in der Cloud unter sharedPlaylists/{id}
//! (siehe shared.rs). Änderungen daran werden hier als `SharedOp` vorgemerkt und von
//! `App::shared_flush` einzeln hochgeladen: jeder Song ist ein eigenes Dokument, die Reihenfolge
//! eine Zahl (`pos`) – so gehen bei gleichzeitigen Änderungen keine Songs verloren.

use std::collections::{HashMap, HashSet};

use serde::{Deserialize, Serialize};

use crate::{
    player::{PlaylistAdd, Track},
    store::now_ms,
};

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Playlist {
    pub id: String,
    pub name: String,
    pub description: String,
    pub created_at: u64,
    pub updated_at: u64,
    pub items: Vec<Item>,
    /// Gemeinsame Playlist (mit Freunden): Mitglieder und Rechte
    #[serde(skip_serializing_if = "Option::is_none")]
    pub shared: Option<Shared>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Item {
    pub id: String,
    pub added_at: u64,
    pub track: Track,
    /// Gemeinsame Playlist: wer den Song hinzugefügt hat (UID, Name) und Stelle in der Reihenfolge
    #[serde(skip_serializing_if = "String::is_empty")]
    pub added_by: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub added_by_name: String,
    #[serde(skip_serializing_if = "is_zero")]
    pub pos: f64,
}

fn is_zero(v: &f64) -> bool {
    *v == 0.0
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Member {
    pub uid: String,
    pub name: String,
}

/// Mitglieder dürfen nur Songs hinzufügen (und eigene wieder entfernen)
pub const MODE_ADD: &str = "add";
/// Mitglieder dürfen alles bearbeiten: hinzufügen, entfernen, Reihenfolge
pub const MODE_EDIT: &str = "edit";

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Shared {
    pub owner: String,
    /// Alle Mitglieder (der Besitzer zuerst)
    pub members: Vec<Member>,
    /// Eingeladen, noch nicht angenommen
    pub invited: Vec<Member>,
    /// `MODE_ADD` oder `MODE_EDIT`
    pub mode: String,
    /// Zähler der Song-Änderungen in der Cloud (neu laden, wenn er sich ändert)
    pub rev: i64,
}

impl Shared {
    pub fn is_owner(&self, me: &str) -> bool {
        !me.is_empty() && self.owner == me
    }

    /// Entfernen und Reihenfolge ändern
    pub fn can_edit(&self, me: &str) -> bool {
        self.is_owner(me) || (self.mode == MODE_EDIT && self.members.iter().any(|m| m.uid == me))
    }

    /// Einen bestimmten Eintrag entfernen (eigene Songs immer)
    pub fn can_remove(&self, me: &str, item: &Item) -> bool {
        self.can_edit(me) || (!me.is_empty() && item.added_by == me)
    }

    pub fn name_of(&self, uid: &str) -> String {
        self.members.iter().chain(self.invited.iter()).find(|m| m.uid == uid).map(|m| m.name.clone()).unwrap_or_else(|| "Jemand".into())
    }
}

/// Vorgemerkte Änderung an einer gemeinsamen Playlist (für die Cloud)
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SharedOp {
    Add { playlist: String, item: Item },
    Pos { playlist: String, item: String, pos: f64 },
    Remove { playlist: String, item: String },
    Rename { playlist: String, name: String },
}

impl SharedOp {
    pub fn playlist(&self) -> &str {
        match self {
            SharedOp::Add { playlist, .. } | SharedOp::Pos { playlist, .. } | SharedOp::Remove { playlist, .. } | SharedOp::Rename { playlist, .. } => playlist,
        }
    }
}

impl PartialEq for Item {
    fn eq(&self, other: &Self) -> bool {
        self.id == other.id && self.pos == other.pos && self.added_by == other.added_by
    }
}

/// Stelle zwischen zwei Nachbarn (None = Anfang/Ende)
pub fn pos_between(prev: Option<f64>, next: Option<f64>) -> f64 {
    match (prev, next) {
        (None, None) => 1.0,
        (Some(p), None) => p + 1.0,
        (None, Some(n)) => n - 1.0,
        (Some(p), Some(n)) => (p + n) / 2.0,
    }
}

/// Songs, die nur hier und nicht in der Cloud liegen – als Einträge von `me`, mit einer Stelle
/// zwischen den Nachbarn, die es dort schon gibt
pub fn missing_items(local: &[Item], cloud: &[Item], me: &Member) -> Vec<Item> {
    let known: HashMap<&str, f64> = cloud.iter().map(|i| (i.id.as_str(), i.pos)).collect();
    let end = cloud.iter().map(|i| i.pos).fold(0.0, f64::max);
    let mut out = Vec::new();
    let mut prev: Option<f64> = None;
    let mut i = 0;
    while i < local.len() {
        if let Some(pos) = known.get(local[i].id.as_str()) {
            prev = Some(*pos);
            i += 1;
            continue;
        }
        // Alle fehlenden hintereinander gleichmäßig in die Lücke
        let run = local[i..].iter().take_while(|l| !known.contains_key(l.id.as_str())).count();
        let next = local.get(i + run).map(|l| known[l.id.as_str()]);
        let (from, step) = match (prev, next) {
            (Some(p), Some(n)) if n > p => (p, (n - p) / (run + 1) as f64),
            (None, Some(n)) => (n - (run + 1) as f64, 1.0),
            (Some(_), None) | (None, None) => (end, 1.0),
            // Dort anders sortiert: gleich hinter den Vorgänger
            (Some(p), Some(_)) => (p, 1.0 / (run + 1) as f64),
        };
        for (k, item) in local[i..i + run].iter().enumerate() {
            out.push(Item { added_by: me.uid.clone(), added_by_name: me.name.clone(), pos: from + step * (k + 1) as f64, ..item.clone() });
        }
        i += run;
    }
    out
}

/// Reihenfolge einer gemeinsamen Playlist: nach Stelle, bei Gleichstand nach Zeit und ID
pub fn sort_items(items: &mut [Item]) {
    items.sort_by(|a, b| a.pos.total_cmp(&b.pos).then(a.added_at.cmp(&b.added_at)).then_with(|| a.id.cmp(&b.id)));
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct File {
    version: u32,
    playlists: Vec<Playlist>,
    /// Noch nicht hochgeladene Änderungen an gemeinsamen Playlists (überstehen einen Neustart)
    #[serde(skip_serializing_if = "Vec::is_empty")]
    ops: Vec<SharedOp>,
}

pub fn new_id() -> String {
    use rand::Rng;
    let mut rng = rand::rng();
    let bytes: [u8; 16] = rng.random();
    // UUID v4 wie crypto.randomUUID()
    let hex: String = bytes
        .iter()
        .enumerate()
        .map(|(i, b)| {
            let b = match i {
                6 => (b & 0x0f) | 0x40,
                8 => (b & 0x3f) | 0x80,
                _ => *b,
            };
            format!("{b:02x}")
        })
        .collect();
    format!("{}-{}-{}-{}-{}", &hex[0..8], &hex[8..12], &hex[12..16], &hex[16..20], &hex[20..32])
}

#[derive(Default)]
pub struct Playlists {
    pub list: Vec<Playlist>,
    /// Gelöschte IDs seit dem letzten Abgleich (für die Cloud)
    pub deleted: Vec<String>,
    /// Ich (für gemeinsame Playlists: wer hinzufügt, was ich darf)
    pub me: Member,
    /// Noch nicht hochgeladene Änderungen an gemeinsamen Playlists
    pub ops: Vec<SharedOp>,
    /// Davon gerade unterwegs (bis zur Antwort weiter gespeichert)
    pub sending: Vec<SharedOp>,
    /// Neue Songs (Playlist-ID) seit dem letzten Anzeigen: Läuft die Playlist gerade, kommen sie
    /// auch in die Warteschlange
    pub added: Vec<(String, PlaylistAdd)>,
}

/// Was in `new` gegenüber `old` dazugekommen ist, in Reihenfolge der Playlist
fn added_items(id: &str, old: &[Item], new: &[Item]) -> Vec<(String, PlaylistAdd)> {
    let known: HashSet<&str> = old.iter().map(|i| i.id.as_str()).collect();
    let end = new.iter().rposition(|i| known.contains(i.id.as_str())).map_or(0, |i| i + 1);
    let fresh = new.iter().enumerate().filter(|(_, i)| !known.contains(i.id.as_str()));
    fresh.map(|(n, i)| (id.to_string(), PlaylistAdd { track: i.track.clone(), prev: n.checked_sub(1).map(|p| new[p].track.clone()), last: n >= end })).collect()
}

impl Playlists {
    pub fn load(store: &crate::store::Store) -> Self {
        let file: File = serde_json::from_value(store.playlists_raw()).unwrap_or_default();
        Self { list: file.playlists, ops: file.ops, ..Default::default() }
    }

    pub fn save(&self, store: &crate::store::Store) {
        let ops = self.sending.iter().chain(&self.ops).cloned().collect();
        let file = File { version: 1, playlists: self.list.clone(), ops };
        if let Ok(value) = serde_json::to_value(&file) {
            store.save_playlists_raw(&value);
        }
    }

    pub fn get(&self, id: &str) -> Option<&Playlist> {
        self.list.iter().find(|p| p.id == id)
    }

    pub fn create(&mut self, name: &str, tracks: Vec<Track>) -> String {
        let now = now_ms();
        let name = if name.trim().is_empty() { "Neue Playlist".to_string() } else { name.trim().to_string() };
        let playlist = Playlist {
            id: new_id(),
            name,
            description: String::new(),
            created_at: now,
            updated_at: now,
            items: tracks.into_iter().map(|track| Item { id: new_id(), added_at: now, track: slim(track), ..Default::default() }).collect(),
            shared: None,
        };
        let id = playlist.id.clone();
        self.list.insert(0, playlist);
        id
    }

    /// Darf ich diese Playlist umbenennen bzw. löschen? (Gemeinsame: nur der Besitzer)
    pub fn is_mine(&self, id: &str) -> bool {
        self.get(id).is_some_and(|p| p.shared.as_ref().is_none_or(|s| s.is_owner(&self.me.uid)))
    }

    /// Darf ich Einträge entfernen und die Reihenfolge ändern?
    pub fn can_edit(&self, id: &str) -> bool {
        self.get(id).is_some_and(|p| p.shared.as_ref().is_none_or(|s| s.can_edit(&self.me.uid)))
    }

    /// Darf ich diesen Eintrag entfernen?
    pub fn can_remove(&self, id: &str, index: usize) -> bool {
        self.get(id).is_some_and(|p| match (&p.shared, p.items.get(index)) {
            (None, _) => true,
            (Some(s), Some(item)) => s.can_remove(&self.me.uid, item),
            (Some(_), None) => false,
        })
    }

    pub fn rename(&mut self, id: &str, name: &str) {
        if !self.is_mine(id) {
            return;
        }
        if let Some(p) = self.list.iter_mut().find(|p| p.id == id) {
            if !name.trim().is_empty() {
                p.name = name.trim().to_string();
                p.updated_at = now_ms();
                if p.shared.is_some() {
                    self.ops.push(SharedOp::Rename { playlist: id.to_string(), name: p.name.clone() });
                }
            }
        }
    }

    pub fn delete(&mut self, id: &str) {
        self.list.retain(|p| p.id != id);
        self.deleted.push(id.to_string());
    }

    /// Songs anhängen; gibt die Anzahl der neuen zurück (Doppelte werden übersprungen)
    pub fn add(&mut self, id: &str, tracks: Vec<Track>) -> usize {
        let len = self.get(id).map_or(0, |p| p.items.len());
        self.insert(id, len, tracks)
    }

    /// Neuer Eintrag (bei gemeinsamen Playlists mit „von wem“)
    fn new_item(&self, shared: bool, now: u64, track: Track) -> Item {
        let mut item = Item { id: new_id(), added_at: now, track: slim(track), ..Default::default() };
        if shared {
            item.added_by = self.me.uid.clone();
            item.added_by_name = self.me.name.clone();
        }
        item
    }

    /// Songs an Stelle `at` einfügen (Ziehen); Doppelte werden übersprungen
    pub fn insert(&mut self, id: &str, at: usize, tracks: Vec<Track>) -> usize {
        let Some(index) = self.list.iter().position(|p| p.id == id) else { return 0 };
        let shared = self.list[index].shared.is_some();
        let mut existing: std::collections::HashSet<String> =
            self.list[index].items.iter().map(|i| format!("{}:{}", i.track.source, i.track.id)).collect();
        let now = now_ms();
        let mut at = at.min(self.list[index].items.len());
        let mut added = 0;
        for track in tracks {
            if existing.insert(format!("{}:{}", track.source, track.id)) {
                let mut item = self.new_item(shared, now, track);
                let p = &mut self.list[index];
                if shared {
                    item.pos = pos_between(at.checked_sub(1).map(|i| p.items[i].pos), p.items.get(at).map(|i| i.pos));
                    self.ops.push(SharedOp::Add { playlist: id.to_string(), item: item.clone() });
                }
                let prev = at.checked_sub(1).map(|i| p.items[i].track.clone());
                self.added.push((id.to_string(), PlaylistAdd { track: item.track.clone(), prev, last: at == p.items.len() }));
                p.items.insert(at, item);
                at += 1;
                added += 1;
            }
        }
        let p = &mut self.list[index];
        if added > 0 {
            p.updated_at = now;
        }
        added
    }

    /// Eintrag verschieben: von `from` in die Lücke `gap` (0 = ganz oben, len = ganz unten)
    pub fn move_item(&mut self, id: &str, from: usize, gap: usize) -> bool {
        if !self.can_edit(id) {
            return false;
        }
        let Some(p) = self.list.iter_mut().find(|p| p.id == id) else { return false };
        if from >= p.items.len() {
            return false;
        }
        let to = if gap > from { gap - 1 } else { gap }.min(p.items.len() - 1);
        if to == from {
            return false;
        }
        let item = p.items.remove(from);
        p.items.insert(to, item);
        p.updated_at = now_ms();
        if p.shared.is_some() {
            let prev = to.checked_sub(1).map(|i| p.items[i].pos);
            let next = p.items.get(to + 1).map(|i| i.pos);
            let pos = pos_between(prev, next);
            // Kein Platz mehr zwischen den Nachbarn (gleiche Zahlen): alle neu durchzählen
            if prev.is_some_and(|v| pos <= v) || next.is_some_and(|v| pos >= v) {
                for (i, item) in p.items.iter_mut().enumerate() {
                    let pos = (i + 1) as f64;
                    if item.pos != pos {
                        item.pos = pos;
                        self.ops.push(SharedOp::Pos { playlist: id.to_string(), item: item.id.clone(), pos });
                    }
                }
            } else {
                p.items[to].pos = pos;
                self.ops.push(SharedOp::Pos { playlist: id.to_string(), item: p.items[to].id.clone(), pos });
            }
        }
        true
    }

    /// Eintrag entfernen; `false`, wenn ich das bei einer gemeinsamen Playlist nicht darf
    pub fn remove_item(&mut self, id: &str, index: usize) -> bool {
        if !self.can_remove(id, index) {
            return false;
        }
        if let Some(p) = self.list.iter_mut().find(|p| p.id == id) {
            if index < p.items.len() {
                let item = p.items.remove(index);
                p.updated_at = now_ms();
                if p.shared.is_some() {
                    self.ops.push(SharedOp::Remove { playlist: id.to_string(), item: item.id });
                }
            }
        }
        true
    }

    /// Eigene Playlist auf „gemeinsam“ umstellen: `cloud` sind die Songs, die jetzt in der Cloud
    /// liegen, `before` und `name_before` der Stand von hier, als das Hochladen begann. Was sich
    /// seitdem hier geändert hat, wird als Änderung nachgereicht – es geht kein Song verloren.
    pub fn become_shared(&mut self, id: &str, name: &str, shared: Shared, cloud: &[Item], before: &[Item], name_before: &str) -> bool {
        let me = self.me.clone();
        let Some(p) = self.list.iter_mut().find(|p| p.id == id) else { return false };
        let here: HashMap<&str, &Item> = p.items.iter().map(|i| (i.id.as_str(), i)).collect();
        let started: HashSet<&str> = before.iter().map(|i| i.id.as_str()).collect();
        let mut items = Vec::new();
        for item in cloud {
            match here.get(item.id.as_str()) {
                // Pfade lokaler Dateien kennt nur dieser PC
                Some(own) => items.push(Item { track: own.track.clone(), ..item.clone() }),
                None if started.contains(item.id.as_str()) => self.ops.push(SharedOp::Remove { playlist: id.to_string(), item: item.id.clone() }),
                None => items.push(item.clone()),
            }
        }
        for item in missing_items(&p.items, cloud, &me) {
            self.ops.push(SharedOp::Add { playlist: id.to_string(), item: item.clone() });
            items.push(item);
        }
        sort_items(&mut items);
        if p.name == name_before {
            p.name = name.to_string();
        } else {
            self.ops.push(SharedOp::Rename { playlist: id.to_string(), name: p.name.clone() });
        }
        self.added.extend(added_items(id, &p.items, &items));
        p.items = items;
        p.shared = Some(shared);
        p.updated_at = now_ms();
        // Unter users/{uid}/playlists gilt sie als gelöscht (liegt jetzt unter sharedPlaylists/)
        self.deleted.push(id.to_string());
        true
    }

    /// Freigabe beendet: wieder eine eigene Playlist, mit allen Songs
    pub fn become_own(&mut self, id: &str) {
        self.ops.retain(|o| o.playlist() != id);
        let Some(p) = self.list.iter_mut().find(|p| p.id == id) else { return };
        p.shared = None;
        p.updated_at = now_ms();
        for item in p.items.iter_mut() {
            item.added_by.clear();
            item.added_by_name.clear();
            item.pos = 0.0;
        }
        // Unter users/{uid}/playlists wieder hochladen
        self.deleted.retain(|d| d != id);
    }

    /// Songs einer gemeinsamen Playlist aus der Cloud übernehmen. Pfade lokaler Dateien (nur auf
    /// diesem PC bekannt) bleiben erhalten. Gibt zurück, ob sich etwas geändert hat.
    pub fn set_shared_items(&mut self, id: &str, mut items: Vec<Item>) -> bool {
        let Some(p) = self.list.iter_mut().find(|p| p.id == id) else { return false };
        sort_items(&mut items);
        for item in items.iter_mut() {
            if let Some(own) = p.items.iter().find(|o| o.id == item.id) {
                if own.track.path.is_some() {
                    item.track = own.track.clone();
                }
            }
        }
        if p.items == items {
            return false;
        }
        self.added.extend(added_items(id, &p.items, &items));
        p.items = items;
        p.updated_at = now_ms();
        true
    }

    /// Stand aus der Cloud übernehmen: neuere Fassungen ersetzen, gelöschte entfernen.
    /// Gibt zurück, ob sich etwas geändert hat.
    pub fn apply_remote(&mut self, remote: Vec<(Playlist, bool)>) -> bool {
        let mut changed = false;
        for (r, deleted) in remote {
            let index = self.list.iter().position(|p| p.id == r.id);
            // Gemeinsame Playlists gleicht shared.rs ab (hier liegt höchstens ein alter Stand)
            if index.is_some_and(|i| self.list[i].shared.is_some()) || r.shared.is_some() {
                continue;
            }
            if deleted {
                if let Some(i) = index {
                    if self.list[i].updated_at <= r.updated_at {
                        self.list.remove(i);
                        changed = true;
                    }
                }
                continue;
            }
            if let Some(i) = index {
                if self.list[i].updated_at >= r.updated_at {
                    continue;
                }
                // Lokale Dateien: Pfad vom eigenen PC behalten
                let mut r = r;
                for item in r.items.iter_mut() {
                    if let Some(own) = self.list[i].items.iter().find(|o| o.id == item.id) {
                        if own.track.path.is_some() {
                            item.track.path = own.track.path.clone();
                        }
                    }
                }
                self.added.extend(added_items(&r.id, &self.list[i].items, &r.items));
                self.list[i] = r;
            } else {
                self.list.push(r);
            }
            changed = true;
        }
        if changed {
            self.list.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        }
        changed
    }
}

/// Nur die Felder speichern, die zum Abspielen und Anzeigen nötig sind
fn slim(track: Track) -> Track {
    track
}

#[cfg(test)]
mod tests {
    use super::*;

    fn track(id: &str) -> Track {
        Track { source: "local".into(), id: id.into(), title: id.into(), ..Default::default() }
    }

    fn ids(p: &Playlists, id: &str) -> Vec<String> {
        p.get(id).unwrap().items.iter().map(|i| i.track.id.clone()).collect()
    }

    fn entry(id: &str, pos: f64) -> Item {
        Item { id: id.into(), track: track(id), pos, ..Default::default() }
    }

    #[test]
    fn missing_songs_keep_their_place() {
        let me = Member { uid: "me".into(), name: "Ich".into() };
        let local: Vec<Item> = ["a", "b", "c", "d", "e"].iter().map(|i| entry(i, 0.0)).collect();
        for cloud in [vec![], vec![entry("a", 1.0)], vec![entry("c", 3.0)], vec![entry("a", 1.0), entry("d", 4.0)], vec![entry("b", 2.0), entry("e", 5.0)]] {
            let mut all = missing_items(&local, &cloud, &me);
            assert!(all.iter().all(|i| i.added_by == "me" && i.added_by_name == "Ich"));
            all.extend(cloud);
            sort_items(&mut all);
            assert_eq!(all.iter().map(|i| i.id.as_str()).collect::<String>(), "abcde");
        }
    }

    #[test]
    fn become_shared_loses_nothing() {
        let mut p = Playlists { me: Member { uid: "me".into(), name: "Ich".into() }, ..Default::default() };
        let id = p.create("Test", vec![track("a"), track("b"), track("c")]);
        p.list[0].items[0].track.path = Some("C:\\a.mp3".into());
        let before = p.list[0].items.clone();
        let mut cloud = missing_items(&before, &[], &p.me);
        cloud[0].track.path = None;
        cloud.push(Item { id: "friend".into(), track: track("f"), added_by: "bob".into(), pos: 9.0, ..Default::default() });
        // Während des Hochladens: b entfernt, x hinzugefügt, umbenannt
        assert!(p.remove_item(&id, 1));
        p.insert(&id, 1, vec![track("x")]);
        p.rename(&id, "Neu");
        assert!(p.become_shared(&id, "Test", Shared::default(), &cloud, &before, "Test"));
        assert_eq!(ids(&p, &id), ["a", "x", "c", "f"]);
        assert_eq!(p.list[0].items[0].track.path.as_deref(), Some("C:\\a.mp3"));
        assert_eq!(p.list[0].name, "Neu");
        assert_eq!(p.deleted, [id.clone()]);
        assert!(matches!(&p.ops[..], [SharedOp::Remove { item, .. }, SharedOp::Add { .. }, SharedOp::Rename { .. }] if *item == before[1].id));
    }

    #[test]
    fn added_songs_are_noted() {
        let show = |list: &[(String, PlaylistAdd)]| {
            list.iter().map(|(_, a)| format!("{}{}{}", a.prev.as_ref().map_or("", |p| p.id.as_str()), a.track.id, if a.last { "!" } else { "" })).collect::<Vec<_>>()
        };
        let items = |ids: &str| ids.chars().map(|c| entry(&c.to_string(), 0.0)).collect::<Vec<_>>();
        assert_eq!(show(&added_items("p", &items("abc"), &items("axbcyz"))), ["ax", "cy!", "yz!"]);
        assert!(added_items("p", &items("abc"), &items("cb")).is_empty());
        let mut p = Playlists::default();
        let id = p.create("Test", vec![track("a"), track("b")]);
        assert!(p.added.is_empty());
        p.insert(&id, 1, vec![track("x"), track("a")]);
        p.add(&id, vec![track("y")]);
        assert_eq!(show(&p.added), ["ax", "by!"]);
    }

    #[test]
    fn pending_changes_survive_a_restart() {
        let item = entry("a", 1.5);
        let ops = vec![
            SharedOp::Add { playlist: "p".into(), item },
            SharedOp::Pos { playlist: "p".into(), item: "b".into(), pos: 2.0 },
            SharedOp::Remove { playlist: "p".into(), item: "c".into() },
            SharedOp::Rename { playlist: "p".into(), name: "Neu".into() },
        ];
        let text = serde_json::to_string(&File { version: 1, playlists: vec![], ops: ops.clone() }).unwrap();
        assert_eq!(serde_json::from_str::<File>(&text).unwrap().ops, ops);
        // Datei einer älteren Version
        assert!(serde_json::from_str::<File>(r#"{"version":1,"playlists":[]}"#).unwrap().ops.is_empty());
    }

    #[test]
    fn move_and_insert() {
        let mut p = Playlists::default();
        let id = p.create("Test", vec![track("a"), track("b"), track("c"), track("d")]);
        // a nach unten hinter c (Lücke 3)
        assert!(p.move_item(&id, 0, 3));
        assert_eq!(ids(&p, &id), ["b", "c", "a", "d"]);
        // d ganz nach oben
        assert!(p.move_item(&id, 3, 0));
        assert_eq!(ids(&p, &id), ["d", "b", "c", "a"]);
        // gleiche Stelle: nichts
        assert!(!p.move_item(&id, 1, 1));
        assert!(!p.move_item(&id, 1, 2));
        // ganz ans Ende
        assert!(p.move_item(&id, 0, 4));
        assert_eq!(ids(&p, &id), ["b", "c", "a", "d"]);
        // Einfügen an Stelle 1, Doppelte übersprungen
        assert_eq!(p.insert(&id, 1, vec![track("x"), track("a"), track("y")]), 2);
        assert_eq!(ids(&p, &id), ["b", "x", "y", "c", "a", "d"]);
    }
}
