//! Gemeinsame Playlists mit Freunden. Liegen in Firestore (Regeln: firebase/firestore.rules):
//!  sharedPlaylists/{id}              – Name, Besitzer, Mitglieder (`members`, UIDs), Namen (`names`),
//!                                      Eingeladene (`invited`), Rechte (`mode`: "add" | "edit"),
//!                                      Änderungszähler `rev`. Lesen nur Mitglieder und Eingeladene.
//!  sharedPlaylists/{id}/items/{item} – ein Dokument je Song: { track, addedBy, addedByName, addedAt, pos }
//!
//! Jeder Song ist ein eigenes Dokument und die Reihenfolge eine Zahl (`pos`, zwischen den
//! Nachbarn): Wenn zwei gleichzeitig Songs hinzufügen, entfernen oder verschieben, berührt jede
//! Änderung nur ihr eigenes Dokument – es geht nichts verloren. Jede Änderung zählt `rev` hoch
//! (Firestore-„increment“, ebenfalls ohne Konflikt); beim Abgleich (jede Minute, eine Abfrage)
//! und beim Öffnen der Playlist werden die Songs nur neu geholt, wenn sich `rev` geändert hat.
//!
//! Beim Teilen wird zuerst das Dokument angelegt, dann kommen die Songs. Solange steht `rev` auf
//! `NOT_READY` (wie in der Android-App): So eine Playlist gilt noch nicht als geteilt und wird beim
//! Abgleich übersprungen – sonst würde nach einem Abbruch eine halbe Liste die eigene ersetzen.
//! Beim Beenden der Freigabe genauso: erst `NOT_READY`, dann hier umstellen, dann löschen.
//!
//! Einladen geht über inbox/ (Art "shared", mit Spamschutz wie bei Songs/Playlists). Wer
//! annimmt, trägt sich selbst in `members` ein (das erlauben die Regeln nur Eingeladenen).
//! Die Playlist liegt lokal mit in playlists.json (für die Seitenleiste und ohne Netz), wird
//! aber nicht mit den eigenen Playlists unter users/{uid}/playlists abgeglichen.

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex},
};

use serde_json::{json, Value};

use crate::{
    account::{doc_name, to_fields, Account},
    friends::{button_row, for_friend, menu_row},
    nav::PageKind,
    pages::PageData,
    player::Track,
    playlists::{missing_items, sort_items, Item, Member, Playlist, Shared, SharedOp, MODE_ADD, MODE_EDIT},
    store::now_ms,
    App,
};

pub const COLLECTION: &str = "sharedPlaylists";
/// Höchstens so viele Mitglieder (mit Besitzer und Eingeladenen)
pub const MAX_MEMBERS: usize = 20;
/// Höchstens so viele Songs (Firestore liest sie alle beim Öffnen)
pub const MAX_ITEMS: usize = 2000;
/// Stand von `rev`, solange die Songs noch hochgeladen werden
const NOT_READY: i64 = -1;
/// Beim Öffnen einer gemeinsamen Playlist höchstens so oft neu nachsehen
const OPEN_REFRESH_MS: u64 = 15_000;

#[derive(Default)]
pub struct SharedState {
    /// Abgleich und Hochladen nacheinander (sonst überholt ein alter Stand einen neuen)
    lock: tokio::sync::Mutex<()>,
    /// Playlists, die gerade geteilt oder beendet werden: Abgleich lässt sie in Ruhe
    busy: Mutex<HashSet<String>>,
    /// Zuletzt beim Öffnen nachgesehen (je Playlist)
    opened: Mutex<HashMap<String, u64>>,
}

fn doc_path(id: &str) -> String {
    format!("{COLLECTION}/{id}")
}

fn item_path(id: &str, item: &str) -> String {
    format!("{COLLECTION}/{id}/items/{item}")
}

fn text(v: &Value, key: &str) -> String {
    v[key].as_str().unwrap_or("").to_string()
}

fn uids(v: &Value) -> Vec<String> {
    v.as_array().map(|a| a.iter().filter_map(|u| u.as_str()).map(str::to_string).collect()).unwrap_or_default()
}

/// Dokument sharedPlaylists/{id} → (Name, Mitglieder/Rechte, angelegt)
pub fn parse_doc(v: &Value) -> (String, Shared, u64) {
    let names = &v["names"];
    let member = |uid: String| {
        let name = names[uid.as_str()].as_str().filter(|n| !n.is_empty()).unwrap_or("Jemand").to_string();
        Member { uid, name }
    };
    let owner = text(v, "owner");
    let mut members: Vec<Member> = uids(&v["members"]).into_iter().map(member).collect();
    // Besitzer zuerst
    members.sort_by_key(|m| m.uid != owner);
    members.dedup_by(|a, b| a.uid == b.uid);
    let invited = uids(&v["invited"]).into_iter().filter(|u| !members.iter().any(|m| &m.uid == u)).map(member).collect();
    let mode = if v["mode"].as_str() == Some(MODE_EDIT) { MODE_EDIT } else { MODE_ADD };
    let shared = Shared { owner, members, invited, mode: mode.into(), rev: v["rev"].as_i64().unwrap_or(0) };
    (text(v, "name"), shared, v["createdAt"].as_u64().unwrap_or(0))
}

/// Dokument items/{id} → Eintrag
pub fn parse_item(id: &str, v: &Value) -> Option<Item> {
    let track: Track = serde_json::from_value(v["track"].clone()).ok().filter(|t: &Track| !t.id.is_empty())?;
    Some(Item {
        id: id.to_string(),
        added_at: v["addedAt"].as_u64().unwrap_or(0),
        track,
        added_by: text(v, "addedBy"),
        added_by_name: text(v, "addedByName"),
        pos: v["pos"].as_f64().unwrap_or(0.0),
    })
}

/// Eintrag für die Cloud: lokale Pfade bleiben privat (wie beim Schicken an Freunde)
pub fn item_value(item: &Item) -> Value {
    json!({
        "track": serde_json::to_value(for_friend(&item.track)).unwrap_or(Value::Null),
        "addedBy": item.added_by,
        "addedByName": item.added_by_name,
        "addedAt": item.added_at,
        // Immer als Kommazahl (die Regeln prüfen nur „number“)
        "pos": item.pos as f64,
    })
}

/// Dokument einer neu geteilten Playlist
pub fn doc_value(name: &str, shared: &Shared, created: u64) -> Value {
    let mut names = serde_json::Map::new();
    for m in shared.members.iter().chain(shared.invited.iter()) {
        names.insert(m.uid.clone(), json!(m.name));
    }
    json!({
        "owner": shared.owner,
        "name": name,
        "members": shared.members.iter().map(|m| m.uid.clone()).collect::<Vec<_>>(),
        "names": names,
        "invited": shared.invited.iter().map(|m| m.uid.clone()).collect::<Vec<_>>(),
        "mode": shared.mode,
        "rev": shared.rev,
        "createdAt": created,
    })
}

fn strings(values: &[&str]) -> Value {
    json!({ "values": values.iter().map(|v| json!({ "stringValue": v })).collect::<Vec<_>>() })
}

/// Änderungszähler hochzählen (ohne Konflikt, auch wenn andere gleichzeitig zählen)
fn bump(id: &str) -> Value {
    json!({ "transform": { "document": doc_name(&doc_path(id)), "fieldTransforms": [{ "fieldPath": "rev", "increment": { "integerValue": "1" } }] } })
}

/// Feldpfad names.`uid` (UIDs können mit Ziffern beginnen)
fn name_path(uid: &str) -> String {
    format!("names.`{uid}`")
}

/// Sich selbst eintragen (Einladung annehmen): Name, Mitglied, nicht mehr eingeladen
fn join_write(id: &str, me: &Member) -> Value {
    let mut names = serde_json::Map::new();
    names.insert(me.uid.clone(), json!(me.name));
    json!({
        "update": { "name": doc_name(&doc_path(id)), "fields": to_fields(&json!({ "names": names })) },
        "updateMask": { "fieldPaths": [name_path(&me.uid)] },
        "updateTransforms": [
            { "fieldPath": "members", "appendMissingElements": strings(&[&me.uid]) },
            { "fieldPath": "invited", "removeAllFromArray": strings(&[&me.uid]) },
        ],
        "currentDocument": { "exists": true }
    })
}

/// Aus einer Liste (members/invited) austragen
fn remove_write(id: &str, field: &str, uid: &str) -> Value {
    json!({ "transform": { "document": doc_name(&doc_path(id)), "fieldTransforms": [{ "fieldPath": field, "removeAllFromArray": strings(&[uid]) }] } })
}

/// Besitzer lädt ein: Name merken und in `invited` aufnehmen
fn invite_write(id: &str, friend: &Member) -> Value {
    let mut names = serde_json::Map::new();
    names.insert(friend.uid.clone(), json!(friend.name));
    json!({
        "update": { "name": doc_name(&doc_path(id)), "fields": to_fields(&json!({ "names": names })) },
        "updateMask": { "fieldPaths": [name_path(&friend.uid)] },
        "updateTransforms": [{ "fieldPath": "invited", "appendMissingElements": strings(&[&friend.uid]) }],
        "currentDocument": { "exists": true }
    })
}

/// Neue gemeinsame Playlist anlegen (nur wenn es sie noch nicht gibt)
fn create_write(id: &str, name: &str, shared: &Shared, created: u64) -> Value {
    json!({
        "update": { "name": doc_name(&doc_path(id)), "fields": to_fields(&doc_value(name, shared, created)) },
        "currentDocument": { "exists": false }
    })
}

/// Song hochladen (beim Teilen einer bestehenden Playlist)
fn item_write(id: &str, item: &Item) -> Value {
    json!({ "update": { "name": doc_name(&item_path(id, &item.id)), "fields": to_fields(&item_value(item)) } })
}

fn field_write(id: &str, data: Value) -> Value {
    let fields: Vec<String> = data.as_object().map(|o| o.keys().cloned().collect()).unwrap_or_default();
    json!({
        "update": { "name": doc_name(&doc_path(id)), "fields": to_fields(&data) },
        "updateMask": { "fieldPaths": fields },
        "currentDocument": { "exists": true }
    })
}

/// Freigabe beenden: niemand mehr dabei außer dem Besitzer, und für alle Geräte „nicht geteilt“
fn unshare_write(id: &str, owner: &str) -> Value {
    field_write(id, json!({ "rev": NOT_READY, "members": [owner], "invited": [] }))
}

/// Vorgemerkte Änderungen einer Playlist → Schreibvorgänge. Zwei Gruppen: Hinzufügen/Entfernen/
/// Umbenennen (können nicht an anderen scheitern) und Verschieben (scheitert, wenn jemand den
/// Song gerade entfernt hat – dann wird neu geladen). Jede Gruppe zählt `rev` einmal hoch.
pub fn op_writes(id: &str, ops: &[SharedOp]) -> (Vec<Value>, Vec<Value>) {
    let mut main = Vec::new();
    let mut moves = Vec::new();
    let mut songs = false;
    for op in ops {
        match op {
            SharedOp::Add { item, .. } => {
                songs = true;
                main.push(json!({
                    "update": { "name": doc_name(&item_path(id, &item.id)), "fields": to_fields(&item_value(item)) },
                    "currentDocument": { "exists": false }
                }));
            }
            SharedOp::Remove { item, .. } => {
                songs = true;
                main.push(json!({ "delete": doc_name(&item_path(id, item)) }));
            }
            SharedOp::Rename { name, .. } => main.push(field_write(id, json!({ "name": name }))),
            SharedOp::Pos { item, pos, .. } => moves.push(json!({
                "update": { "name": doc_name(&item_path(id, item)), "fields": to_fields(&json!({ "pos": *pos as f64 })) },
                "updateMask": { "fieldPaths": ["pos"] },
                "currentDocument": { "exists": true }
            })),
        }
    }
    if songs {
        main.push(bump(id));
    }
    if !moves.is_empty() {
        moves.push(bump(id));
    }
    (main, moves)
}

/// Lohnt sich ein neuer Versuch später (Netz weg), oder wurde die Änderung abgelehnt?
fn retry_later(e: &str) -> bool {
    let m = e.to_lowercase();
    !(m.contains("verweigert") || m.contains("not found") || m.contains("no document") || m.contains("exists") || m.contains("precondition"))
}

/// Beim Löschen des Kontos: eigene gemeinsame Playlists löschen, aus fremden austreten
pub async fn delete_cloud_data(account: &Account, uid: &str) {
    let Ok(found) = account.query(COLLECTION, &[("members", "ARRAY_CONTAINS", json!(uid))]).await else { return };
    for (id, doc) in found {
        if doc["owner"].as_str() == Some(uid) {
            let _ = delete_all(account, &id).await;
        } else {
            let _ = account.commit(vec![remove_write(&id, "members", uid)]).await;
        }
    }
}

/// Neue gemeinsame Playlist mit allen Songs hochladen. Erst wenn alle da sind, gilt sie als
/// geteilt (`rev` 0); bis dahin lässt der Abgleich sie in Ruhe.
async fn upload_new(account: &Account, id: &str, name: &str, shared: &Shared, created: u64, items: &[Item]) -> Result<(), String> {
    let create = || vec![create_write(id, name, shared, created)];
    if let Err(e) = account.commit(create()).await {
        if retry_later(&e) {
            return Err(e);
        }
        // Ein früherer Versuch blieb auf halbem Weg stehen: weg damit und noch einmal
        match account.get_doc(&doc_path(id)).await {
            Ok(Some(doc)) if parse_doc(&doc).1.rev == NOT_READY => {}
            Ok(Some(_)) => return Err("Die Playlist ist schon geteilt – sie wird gleich abgeglichen.".into()),
            _ => return Err(e),
        }
        delete_all(account, id).await?;
        account.commit(create()).await?;
    }
    let mut writes: Vec<Value> = items.iter().map(|item| item_write(id, item)).collect();
    writes.push(bump(id));
    if let Err(e) = account.commit(writes).await {
        // Halb geteilt: aufräumen. Geht auch das nicht, macht es der nächste Versuch.
        let _ = delete_all(account, id).await;
        return Err(e);
    }
    Ok(())
}

/// Alle Songs und dann die Playlist selbst löschen (nur der Besitzer)
async fn delete_all(account: &Account, id: &str) -> Result<(), String> {
    let items = account.list_docs_named(&format!("{}/items", doc_path(id))).await?;
    let mut writes: Vec<Value> = items.iter().map(|(item, _)| json!({ "delete": doc_name(&item_path(id, item)) })).collect();
    writes.push(json!({ "delete": doc_name(&doc_path(id)) }));
    account.commit(writes).await
}

/// „Lea und Max“, „Lea, Max und Tom“
pub fn names_text(names: &[String]) -> String {
    match names {
        [] => String::new(),
        [one] => one.clone(),
        [rest @ .., last] => format!("{} und {last}", rest.join(", ")),
    }
}

/// Spalte „Album“ der Songzeilen einer gemeinsamen Playlist: wer den Song hinzugefügt hat
pub fn added_by_text(item: &Item, me: &str) -> String {
    if item.added_by.is_empty() {
        String::new()
    } else if item.added_by == me {
        "Hinzugefügt von dir".into()
    } else {
        format!("Hinzugefügt von {}", if item.added_by_name.is_empty() { "Jemand" } else { &item.added_by_name })
    }
}

fn rights_text(mode: &str) -> &'static str {
    if mode == MODE_EDIT {
        "Mitglieder dürfen alles bearbeiten"
    } else {
        "Mitglieder dürfen nur Songs hinzufügen"
    }
}

// --- Seite --------------------------------------------------------------------------

/// Kopf und Steuerung einer gemeinsamen Playlist (über den Songs)
pub fn page_controls(app: &Arc<App>, p: &mut PageData, playlist: &Playlist, shared: &Shared, me: &str) {
    let others: Vec<String> = shared.members.iter().filter(|m| m.uid != me).map(|m| m.name.clone()).collect();
    let with = if others.is_empty() { "Noch niemand hat angenommen".to_string() } else { format!("Mit {}", names_text(&others)) };
    let id = &playlist.id;
    if shared.is_owner(me) {
        let mut entries = Vec::new();
        let full = shared.members.len() + shared.invited.len() >= MAX_MEMBERS;
        if !full {
            for f in app.friends.friends.lock().unwrap().iter() {
                if !shared.members.iter().chain(shared.invited.iter()).any(|m| m.uid == f.uid) {
                    entries.push((format!("shared:invite:{}:{id}", f.uid), format!("{} einladen", f.name)));
                }
            }
        }
        if shared.mode == MODE_EDIT {
            entries.push((format!("shared:mode-add:{id}"), "Nur Hinzufügen erlauben".into()));
        } else {
            entries.push((format!("shared:mode-edit:{id}"), "Alles bearbeiten erlauben".into()));
        }
        entries.push((format!("shared:end:{id}"), "Freigabe beenden".into()));
        menu_row(p, &format!("Gemeinsame Playlist · {with}"), rights_text(&shared.mode), "Verwalten", entries);
    } else {
        let mine = if shared.can_edit(me) {
            "Du darfst Songs hinzufügen, entfernen und verschieben"
        } else {
            "Du darfst Songs hinzufügen und deine eigenen wieder entfernen"
        };
        menu_row(
            p,
            &format!("Gemeinsame Playlist von {} · {with}", shared.name_of(&shared.owner)),
            mine,
            "Optionen",
            vec![(format!("shared:leave:{id}"), "Playlist verlassen".into())],
        );
    }
}

/// Liste der Mitglieder (unter den Songs)
pub fn page_members(p: &mut PageData, playlist: &Playlist, shared: &Shared, me: &str) {
    p.heading("Mitglieder");
    let owner = shared.is_owner(me);
    let count = |uid: &str| playlist.items.iter().filter(|i| i.added_by == uid).count();
    let songs = |n: usize| if n == 1 { "1 Song hinzugefügt".to_string() } else { format!("{n} Songs hinzugefügt") };
    for m in &shared.members {
        let you = if m.uid == me { " (du)" } else { "" };
        let role = if m.uid == shared.owner { "Besitzer" } else { "Mitglied" };
        let sub = format!("{role} · {}", songs(count(&m.uid)));
        if owner && m.uid != me {
            button_row(p, &format!("shared:remove:{}:{}", m.uid, playlist.id), &format!("{}{you}", m.name), &sub, "Entfernen");
        } else {
            p.rows.push(crate::pages::RowData { kind: "setting", label: "info".into(), text: format!("{}{you}", m.name), subtext: sub, ..Default::default() });
        }
    }
    for m in &shared.invited {
        if owner {
            button_row(p, &format!("shared:remove:{}:{}", m.uid, playlist.id), &m.name, "Eingeladen · wartet auf Antwort", "Zurückziehen");
        } else {
            p.rows.push(crate::pages::RowData { kind: "setting", label: "info".into(), text: m.name.clone(), subtext: "Eingeladen · wartet auf Antwort".into(), ..Default::default() });
        }
    }
}

/// Eigene (noch nicht geteilte) Playlist: Freunde zum gemeinsamen Bearbeiten einladen
pub fn invite_row(app: &Arc<App>, playlist: &str) -> Option<crate::pages::RowData> {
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
        "Gemeinsam bearbeiten",
        "Lade Freunde ein – sie können dann Songs hinzufügen (was sie dürfen, stellst du ein)",
        "Freund einladen",
        friends.iter().map(|f| (format!("shared:invite:{}:{playlist}", f.uid), f.name.clone())).collect(),
    );
    p.rows.pop()
}

// --- Ablauf --------------------------------------------------------------------------

impl App {
    /// Wer ich bin (für „hinzugefügt von“ und die Rechte)
    fn shared_me(&self) -> Option<Member> {
        let session = self.account.logged_in()?;
        let me = Member { uid: session.uid, name: session.name };
        self.playlists.lock().unwrap().me = me.clone();
        Some(me)
    }

    /// Automatische Tests mit Beispieldaten: nichts in der Cloud
    fn shared_offline(&self) -> bool {
        std::env::var_os("WAVELY_TEST_STEPS").is_some() && std::env::var_os("WAVELY_TEST_ID_TOKEN").is_none()
    }

    fn shared_refresh(self: &Arc<Self>) {
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            a.playlists_changed_local();
            a.refresh_if_showing(|p| matches!(p, PageKind::Playlist(_) | PageKind::Home | PageKind::Friends));
        });
    }

    /// Gemeinsame Playlist wird angezeigt: kurz nachsehen, ob es Neues gibt
    pub fn shared_page_shown(self: &Arc<Self>, id: &str) {
        let is_shared = self.playlists.lock().unwrap().get(id).is_some_and(|p| p.shared.is_some());
        if !is_shared || self.account.logged_in().is_none() || self.shared_offline() {
            return;
        }
        let now = now_ms();
        {
            let mut opened = self.shared.opened.lock().unwrap();
            if opened.get(id).is_some_and(|&t| now.saturating_sub(t) < OPEN_REFRESH_MS) {
                return;
            }
            opened.insert(id.to_string(), now);
        }
        let app = self.clone();
        let id = id.to_string();
        self.rt.spawn(async move { app.shared_sync(Some(id)).await });
    }

    /// Änderungen hochladen (nach jeder lokalen Änderung an einer gemeinsamen Playlist)
    pub fn shared_flush(self: &Arc<Self>) {
        if self.playlists.lock().unwrap().ops.is_empty() || self.shared_offline() {
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            let refetch = {
                let _guard = app.shared.lock.lock().await;
                app.shared_flush_locked().await
            };
            // Abgelehnt: Stand der Cloud holen
            if refetch {
                app.shared_sync(None).await;
            }
        });
    }

    /// Vorgemerkte Änderungen hochladen; `true`, wenn etwas abgelehnt wurde (neu laden)
    async fn shared_flush_locked(self: &Arc<Self>) -> bool {
        if self.account.logged_in().is_none() {
            return false;
        }
        let ops = {
            let mut playlists = self.playlists.lock().unwrap();
            playlists.sending = std::mem::take(&mut playlists.ops);
            playlists.sending.clone()
        };
        if ops.is_empty() {
            return false;
        }
        let mut order: Vec<String> = Vec::new();
        for op in &ops {
            if !order.iter().any(|o| o == op.playlist()) {
                order.push(op.playlist().to_string());
            }
        }
        let mut retry: Vec<SharedOp> = Vec::new();
        let mut bumps: HashMap<String, i64> = HashMap::new();
        let mut refetch: Vec<String> = Vec::new();
        let mut reload: Vec<String> = Vec::new();
        for id in order {
            let mut group: Vec<SharedOp> = ops.iter().filter(|o| o.playlist() == id).cloned().collect();
            for is_move in [false, true] {
                let writes = |group: &[SharedOp]| {
                    let (main, moves) = op_writes(&id, group);
                    if is_move { moves } else { main }
                };
                let mut batch = writes(&group);
                if batch.is_empty() {
                    continue;
                }
                let counts = batch.iter().any(|w| w.get("transform").is_some());
                let mut result = self.account.commit(batch).await;
                // Beim letzten Mal kam der Song doch an (nur die Antwort ging verloren): ohne ihn nochmal
                if !is_move && result.as_ref().is_err_and(|e| e.contains("already exists")) {
                    result = match self.shared_items(&id).await {
                        Ok(there) => {
                            let there: HashSet<String> = there.into_iter().map(|i| i.id).collect();
                            group.retain(|o| !matches!(o, SharedOp::Add { item, .. } if there.contains(&item.id)));
                            reload.push(id.clone());
                            batch = writes(&group);
                            if batch.is_empty() { Ok(()) } else { self.account.commit(batch).await }
                        }
                        Err(e) => Err(e),
                    };
                }
                match result {
                    Ok(()) => {
                        if counts {
                            *bumps.entry(id.clone()).or_default() += 1;
                        }
                    }
                    Err(e) if retry_later(&e) => {
                        retry.extend(group.iter().filter(|o| matches!(o, SharedOp::Pos { .. }) == is_move).cloned());
                    }
                    Err(e) => {
                        eprintln!("[gemeinsam] Änderung abgelehnt: {e}");
                        let name = self.playlists.lock().unwrap().get(&id).map(|p| p.name.clone()).unwrap_or_default();
                        // Abgelehnt: Rechte geändert, entfernt, oder der Song wurde gerade woanders entfernt
                        self.toast(&format!("Die Änderung an „{name}“ ging nicht – die Playlist wird neu geladen."), true);
                        refetch.push(id.clone());
                    }
                }
            }
        }
        let mut playlists = self.playlists.lock().unwrap();
        // Inzwischen abgemeldet: nichts mehr davon behalten
        if playlists.sending.is_empty() {
            return false;
        }
        playlists.sending.clear();
        // Was am Netz scheiterte, beim nächsten Mal zuerst
        retry.append(&mut playlists.ops);
        playlists.ops = retry;
        for p in playlists.list.iter_mut() {
            if let Some(s) = p.shared.as_mut() {
                if refetch.contains(&p.id) || reload.contains(&p.id) {
                    s.rev = -1;
                } else if let Some(n) = bumps.get(&p.id) {
                    // Eigene Änderungen: nicht deswegen neu laden (andere zählen weiter hoch)
                    s.rev += n;
                }
            }
        }
        playlists.save(&self.store);
        !refetch.is_empty()
    }

    /// Alle Songs einer gemeinsamen Playlist aus der Cloud
    async fn shared_items(&self, id: &str) -> Result<Vec<Item>, String> {
        let docs = self.account.list_docs_named(&format!("{}/items", doc_path(id))).await?;
        Ok(docs.iter().filter_map(|(item, v)| parse_item(item, v)).collect())
    }

    /// Abgleich: gemeinsame Playlists holen (eine Abfrage), Songs nur bei Änderungen.
    /// `force`: diese Playlist auf jeden Fall neu laden.
    pub async fn shared_sync(self: &Arc<Self>, force: Option<String>) {
        if self.shared_offline() {
            return;
        }
        let Some(me) = self.shared_me() else { return };
        let _guard = self.shared.lock.lock().await;
        self.shared_flush_locked().await;
        let found = match self.account.query(COLLECTION, &[("members", "ARRAY_CONTAINS", json!(me.uid))]).await {
            Ok(found) => found,
            Err(e) => {
                eprintln!("[gemeinsam] Abgleich fehlgeschlagen: {e}");
                return;
            }
        };
        let remote: Vec<(String, String, Shared, u64)> = found
            .into_iter()
            .map(|(id, doc)| {
                let (name, shared, created) = parse_doc(&doc);
                (id, name, shared, created)
            })
            .collect();
        let mut changed = false;
        let mut need: Vec<(String, i64)> = Vec::new();
        let mut adopt: Vec<(String, String, Shared)> = Vec::new();
        let mut gone: Vec<(String, bool)> = Vec::new();
        {
            let busy = self.shared.busy.lock().unwrap().clone();
            let mut playlists = self.playlists.lock().unwrap();
            let now = now_ms();
            for (id, name, shared, created) in &remote {
                if busy.contains(id) {
                    continue;
                }
                if shared.rev == NOT_READY {
                    // Meine, und hier noch geteilt: Die Freigabe wurde beendet. Sonst wird sie gerade
                    // erst hochgeladen (oder das Teilen ist abgebrochen): hier nichts ändern.
                    if shared.is_owner(&me.uid) && playlists.get(id).is_some_and(|p| p.shared.is_some()) {
                        playlists.become_own(id);
                        self.account.forget_playlist(id);
                        changed = true;
                    }
                    continue;
                }
                match playlists.list.iter_mut().find(|p| &p.id == id) {
                    // Hier noch eine eigene (Songs ohne „von wem“): nicht einfach ersetzen
                    Some(p) if p.shared.is_none() || p.items.iter().any(|i| i.added_by.is_empty()) => adopt.push((id.clone(), name.clone(), shared.clone())),
                    Some(p) => {
                        let local_rev = p.shared.as_ref().map(|s| s.rev);
                        if local_rev != Some(shared.rev) || force.as_deref() == Some(id) {
                            need.push((id.clone(), shared.rev));
                        }
                        let mut s = shared.clone();
                        s.rev = local_rev.unwrap_or(-1);
                        if p.shared.as_ref() != Some(&s) || p.name != *name {
                            p.shared = Some(s);
                            p.name = name.clone();
                            changed = true;
                        }
                    }
                    None => {
                        playlists.list.push(Playlist {
                            id: id.clone(),
                            name: name.clone(),
                            description: String::new(),
                            created_at: if *created > 0 { *created } else { now },
                            updated_at: now,
                            items: Vec::new(),
                            shared: Some(Shared { rev: -1, ..shared.clone() }),
                        });
                        playlists.list.sort_by(|a, b| b.created_at.cmp(&a.created_at));
                        need.push((id.clone(), shared.rev));
                        changed = true;
                    }
                }
            }
            // Nicht mehr dabei (entfernt, verlassen, Freigabe beendet)
            let there = |id: &str| remote.iter().any(|(r, _, s, _)| r == id && s.rev != NOT_READY);
            let pending: HashSet<String> = playlists.ops.iter().map(|o| o.playlist().to_string()).collect();
            for p in playlists.list.iter() {
                if p.shared.is_some() && !busy.contains(&p.id) && !pending.contains(&p.id) && !there(&p.id) {
                    gone.push((p.name.clone(), p.shared.as_ref().is_some_and(|s| s.is_owner(&me.uid))));
                }
            }
            if !gone.is_empty() {
                playlists.list.retain(|p| p.shared.is_none() || busy.contains(&p.id) || pending.contains(&p.id) || there(&p.id));
                changed = true;
            }
        }
        for (name, owner) in &gone {
            // Eigene: die Freigabe wurde an einem anderen Gerät beendet – die Playlist kommt
            // beim nächsten Abgleich als eigene zurück
            if !owner {
                self.toast(&format!("„{name}“ wird nicht mehr mit dir geteilt"), false);
            }
        }
        for (id, name, shared) in adopt {
            let result = match self.shared_items(&id).await {
                Ok(items) => self.shared_adopt(&id, &name, &shared, items, &me).await,
                Err(e) => Err(e),
            };
            match result {
                Ok(done) => changed |= done,
                Err(e) => eprintln!("[gemeinsam] {id} noch nicht übernommen: {e}"),
            }
        }
        for (id, rev) in need {
            let items = match self.shared_items(&id).await {
                Ok(items) => items,
                Err(e) => {
                    eprintln!("[gemeinsam] Songs von {id} nicht geladen: {e}");
                    continue;
                }
            };
            let mut playlists = self.playlists.lock().unwrap();
            // Inzwischen hier geändert: erst hochladen, dann beim nächsten Mal übernehmen
            if playlists.ops.iter().any(|o| o.playlist() == id) {
                continue;
            }
            changed |= playlists.set_shared_items(&id, items);
            if let Some(s) = playlists.list.iter_mut().find(|p| p.id == id).and_then(|p| p.shared.as_mut()) {
                s.rev = rev;
            }
        }
        if changed {
            self.shared_refresh();
        }
    }

    /// Beim Abmelden: gemeinsame Playlists liegen in der Cloud – hier entfernen
    pub fn shared_logout(self: &Arc<Self>) {
        {
            let mut p = self.playlists.lock().unwrap();
            p.list.retain(|p| p.shared.is_none());
            p.ops.clear();
            p.sending.clear();
            p.me = Member::default();
        }
        self.playlists_changed_local();
    }

    // --- Aktionen ----------------------------------------------------------------------

    /// Knöpfe und Menüs ("shared:…" ohne Präfix)
    pub fn shared_action(self: &Arc<Self>, action: &str) {
        let (verb, arg) = action.split_once(':').unwrap_or((action, ""));
        // "{uid}:{playlist}"
        let pair = || arg.split_once(':').map(|(a, b)| (a.to_string(), b.to_string()));
        match verb {
            "invite" => {
                if let Some((uid, id)) = pair() {
                    self.shared_invite(uid, id);
                }
            }
            "remove" => {
                if let Some((uid, id)) = pair() {
                    self.shared_remove_member(uid, id);
                }
            }
            "mode-add" => self.shared_set_mode(arg.to_string(), MODE_ADD),
            "mode-edit" => self.shared_set_mode(arg.to_string(), MODE_EDIT),
            "end" => self.shared_ask(arg, "end"),
            "leave" => self.shared_ask(arg, "leave"),
            "accept" => self.shared_accept(arg.to_string()),
            "decline" => self.shared_decline(arg.to_string()),
            _ => {}
        }
    }

    /// Nach einer Aktion: Seite neu, Seitenleiste neu, eigene Playlists hochladen
    fn shared_done(self: &Arc<Self>) {
        let a = self.clone();
        let _ = slint::invoke_from_event_loop(move || {
            a.playlists_changed();
            a.refresh_if_showing(|p| matches!(p, PageKind::Playlist(_) | PageKind::Friends));
        });
    }

    /// Freund einladen; eine eigene Playlist wird dabei zur gemeinsamen
    fn shared_invite(self: &Arc<Self>, uid: String, id: String) {
        if let Err(e) = self.friend_send_allowed(&uid, "shared") {
            self.toast(&e, true);
            return;
        }
        let Some(me) = self.shared_me() else {
            self.toast("Bitte zuerst im Wavely-Konto anmelden (Einstellungen).", true);
            return;
        };
        self.friend_spawn(move |app: Arc<App>, _: String| async move {
            let friend = Member { uid: uid.clone(), name: app.friends.name_of(&uid) };
            let (name, shared, items, created) = {
                let p = app.playlists.lock().unwrap();
                let p = p.get(&id).ok_or("Die Playlist gibt es nicht mehr.")?;
                (p.name.clone(), p.shared.clone(), p.items.clone(), p.created_at)
            };
            let _guard = app.shared.lock.lock().await;
            match shared {
                None => {
                    if items.len() > MAX_ITEMS {
                        return Err(format!("Gemeinsame Playlists können höchstens {MAX_ITEMS} Songs haben."));
                    }
                    app.shared.busy.lock().unwrap().insert(id.clone());
                    let result = app.shared_create(&id, &name, created, &me, &friend, items).await;
                    app.shared.busy.lock().unwrap().remove(&id);
                    result?;
                }
                Some(s) if s.is_owner(&me.uid) => {
                    if s.members.iter().any(|m| m.uid == uid) {
                        return Ok(format!("{} ist schon dabei", friend.name));
                    }
                    if s.members.len() + s.invited.len() >= MAX_MEMBERS && !s.invited.iter().any(|m| m.uid == uid) {
                        return Err(format!("Höchstens {MAX_MEMBERS} Personen pro Playlist."));
                    }
                    app.account.commit(vec![invite_write(&id, &friend)]).await?;
                    let mut playlists = app.playlists.lock().unwrap();
                    if let Some(s) = playlists.list.iter_mut().find(|p| p.id == id).and_then(|p| p.shared.as_mut()) {
                        if !s.invited.iter().any(|m| m.uid == uid) {
                            s.invited.push(friend.clone());
                        }
                    }
                }
                Some(_) => return Err("Nur wer die Playlist erstellt hat, kann einladen.".into()),
            }
            app.friend_send(&me.uid, &uid, "shared", json!({ "shared": { "id": id, "name": name } })).await?;
            app.shared_done();
            Ok(format!("{} zu „{name}“ eingeladen", friend.name))
        });
    }

    /// Eigene Playlist teilen: in die Cloud legen, dann hier umstellen
    async fn shared_create(self: &Arc<Self>, id: &str, name: &str, created: u64, me: &Member, friend: &Member, items: Vec<Item>) -> Result<(), String> {
        let shared = Shared { owner: me.uid.clone(), members: vec![me.clone()], invited: vec![friend.clone()], mode: MODE_ADD.into(), rev: NOT_READY };
        // Bisherige Songs: von mir, Reihenfolge wie bisher
        let uploaded = missing_items(&items, &[], me);
        upload_new(&self.account, id, name, &shared, created, &uploaded).await?;
        self.playlists.lock().unwrap().become_shared(id, name, Shared { rev: 0, ..shared }, &uploaded, &items, name);
        Ok(())
    }

    /// In der Cloud geteilt, hier aber noch eine eigene Playlist (Teilen abgebrochen, oder an einem
    /// anderen Gerät geteilt): Songs, die dort fehlen, zuerst hochladen und erst dann umstellen.
    /// Klappt das nicht, bleibt hier alles, wie es ist.
    async fn shared_adopt(self: &Arc<Self>, id: &str, name: &str, shared: &Shared, cloud: Vec<Item>, me: &Member) -> Result<bool, String> {
        let Some((before, name_before)) = self.playlists.lock().unwrap().get(id).map(|p| (p.items.clone(), p.name.clone())) else { return Ok(false) };
        let mut cloud = cloud;
        let missing = missing_items(&before, &cloud, me);
        let mut rev = shared.rev;
        if !missing.is_empty() {
            let ops: Vec<SharedOp> = missing.iter().map(|i| SharedOp::Add { playlist: id.to_string(), item: i.clone() }).collect();
            self.account.commit(op_writes(id, &ops).0).await?;
            rev += 1;
            cloud.extend(missing);
        }
        Ok(self.playlists.lock().unwrap().become_shared(id, name, Shared { rev, ..shared.clone() }, &cloud, &before, &name_before))
    }

    /// Rechte der Mitglieder ändern (nur Besitzer)
    fn shared_set_mode(self: &Arc<Self>, id: String, mode: &'static str) {
        self.friend_spawn(move |app: Arc<App>, _: String| async move {
            app.account.commit(vec![field_write(&id, json!({ "mode": mode }))]).await?;
            if let Some(s) = app.playlists.lock().unwrap().list.iter_mut().find(|p| p.id == id).and_then(|p| p.shared.as_mut()) {
                s.mode = mode.into();
            }
            app.shared_done();
            Ok(rights_text(mode).to_string())
        });
    }

    /// Mitglied entfernen oder Einladung zurückziehen (nur Besitzer)
    fn shared_remove_member(self: &Arc<Self>, uid: String, id: String) {
        self.friend_spawn(move |app: Arc<App>, _: String| async move {
            let name = app.playlists.lock().unwrap().get(&id).and_then(|p| p.shared.as_ref().map(|s| s.name_of(&uid))).unwrap_or_default();
            app.account.commit(vec![remove_write(&id, "members", &uid), remove_write(&id, "invited", &uid)]).await?;
            if let Some(s) = app.playlists.lock().unwrap().list.iter_mut().find(|p| p.id == id).and_then(|p| p.shared.as_mut()) {
                s.members.retain(|m| m.uid != uid);
                s.invited.retain(|m| m.uid != uid);
            }
            app.shared_done();
            Ok(format!("{name} ist nicht mehr dabei"))
        });
    }

    /// Freigabe beenden (Besitzer): Die Playlist wird wieder eine eigene (mit allen Songs);
    /// `delete`: ganz löschen
    pub fn shared_end(self: &Arc<Self>, id: String, delete: bool) {
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            let _guard = app.shared.lock.lock().await;
            // Songs, die andere gerade erst hinzugefügt haben, sollen bleiben
            app.shared_flush_locked().await;
            let (name, rev) = {
                let p = app.playlists.lock().unwrap();
                let Some(list) = p.get(&id) else { return Err("Die Playlist gibt es nicht mehr.".into()) };
                if !delete && p.ops.iter().any(|o| o.playlist() == id) {
                    return Err("Keine Verbindung – bist du online?".into());
                }
                (list.name.clone(), list.shared.as_ref().map(|s| s.rev))
            };
            let newer = match app.account.get_doc(&doc_path(&id)).await? {
                Some(doc) if !delete && Some(parse_doc(&doc).1.rev) != rev => Some(app.shared_items(&id).await?),
                _ => None,
            };
            // Ab hier gilt sie für alle als nicht mehr geteilt; was schiefgeht, trifft nur noch Reste in der Cloud
            app.account.commit(vec![unshare_write(&id, &me)]).await?;
            {
                let mut playlists = app.playlists.lock().unwrap();
                if let Some(items) = newer {
                    playlists.set_shared_items(&id, items);
                }
                playlists.become_own(&id);
                if delete {
                    playlists.delete(&id);
                }
                playlists.save(&app.store);
            }
            app.account.forget_playlist(&id);
            if let Err(e) = delete_all(&app.account, &id).await {
                eprintln!("[gemeinsam] Reste von {id} nicht gelöscht: {e}");
            }
            app.shared_done();
            if delete {
                let a = app.clone();
                let _ = slint::invoke_from_event_loop(move || a.show_view("home"));
                Ok("Playlist gelöscht".into())
            } else {
                Ok(format!("„{name}“ ist wieder nur deine Playlist"))
            }
        });
    }

    /// Mitglied verlässt die Playlist
    pub fn shared_leave(self: &Arc<Self>, id: String) {
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            let _guard = app.shared.lock.lock().await;
            app.account.commit(vec![remove_write(&id, "members", &me)]).await?;
            let name = {
                let mut playlists = app.playlists.lock().unwrap();
                playlists.ops.retain(|o| o.playlist() != id);
                let name = playlists.get(&id).map(|p| p.name.clone()).unwrap_or_default();
                playlists.list.retain(|p| p.id != id);
                name
            };
            app.shared_done();
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || {
                if a.current_page().is_some_and(|p| matches!(p, PageKind::Playlist(x) if x == id)) {
                    a.show_view("home");
                }
            });
            Ok(format!("Du hast „{name}“ verlassen"))
        });
    }

    /// Einladung annehmen: sich selbst eintragen, Songs holen, Playlist öffnen
    fn shared_accept(self: &Arc<Self>, message: String) {
        let Some(m) = self.friends.inbox.lock().unwrap().iter().find(|m| m.id == message).cloned() else { return };
        let Some((id, name)) = m.shared.clone() else { return };
        let Some(me) = self.shared_me() else { return };
        self.friend_spawn(move |app: Arc<App>, _: String| async move {
            let result = app.account.commit(vec![join_write(&id, &me)]).await;
            app.friend_forget_message(&m.id);
            if let Err(e) = result {
                return Err(if e.contains("verweigert") || e.to_lowercase().contains("no document") {
                    format!("Die Einladung zu „{name}“ gilt nicht mehr.")
                } else {
                    e
                });
            }
            app.shared_sync(Some(id.clone())).await;
            let a = app.clone();
            let _ = slint::invoke_from_event_loop(move || a.open(PageKind::Playlist(id)));
            Ok(format!("Du bist jetzt bei „{name}“ dabei"))
        });
    }

    /// Einladung ablehnen
    fn shared_decline(self: &Arc<Self>, message: String) {
        let Some(m) = self.friends.inbox.lock().unwrap().iter().find(|m| m.id == message).cloned() else { return };
        let Some((id, _)) = m.shared.clone() else { return };
        self.friend_spawn(move |app: Arc<App>, me: String| async move {
            // Gilt die Einladung schon nicht mehr, ist das egal
            let _ = app.account.commit(vec![remove_write(&id, "invited", &me)]).await;
            app.friend_forget_message(&m.id);
            Ok("Einladung abgelehnt".into())
        });
    }

    /// Playlist löschen bzw. verlassen (Knopf „Löschen“/„Verlassen“ der Playlist-Seite)
    pub fn shared_delete(self: &Arc<Self>, id: &str) -> bool {
        let shared = self.playlists.lock().unwrap().get(id).and_then(|p| p.shared.clone());
        let Some(shared) = shared else { return false };
        let me = self.playlists.lock().unwrap().me.uid.clone();
        self.shared_ask(id, if shared.is_owner(&me) { "delete" } else { "leave" });
        true
    }

    /// Vor dem Beenden, Löschen und Verlassen nachfragen (betrifft auch die anderen)
    fn shared_ask(self: &Arc<Self>, id: &str, what: &str) {
        let Some(name) = self.playlists.lock().unwrap().get(id).map(|p| p.name.clone()) else { return };
        let (title, message, confirm) = match what {
            "end" => (
                "Freigabe beenden?",
                format!("„{name}“ bleibt mit allen Songs deine Playlist. Die anderen Mitglieder haben sie danach nicht mehr."),
                "Freigabe beenden",
            ),
            "delete" => ("Gemeinsame Playlist löschen?", format!("„{name}“ wird für alle Mitglieder gelöscht."), "Löschen"),
            _ => ("Playlist verlassen?", format!("Du hast „{name}“ danach nicht mehr. Zurück geht es nur mit einer neuen Einladung."), "Verlassen"),
        };
        *self.dialog_target.lock().unwrap() = Some(format!("shared-{what}:{id}"));
        self.ui(move |ui| {
            use slint::ComponentHandle;
            let d = ui.global::<crate::Dialog>();
            d.set_title(title.into());
            d.set_message(message.into());
            d.set_confirm_text(confirm.into());
            d.set_open(true);
        });
    }

    /// Nachfrage bestätigt (Dialog-Ziel „shared-…:{id}“)
    pub fn shared_confirmed(self: &Arc<Self>, target: &str) {
        let Some((what, id)) = target.strip_prefix("shared-").and_then(|t| t.split_once(':')) else { return };
        match what {
            "end" => self.shared_end(id.to_string(), false),
            "delete" => self.shared_end(id.to_string(), true),
            "leave" => self.shared_leave(id.to_string()),
            _ => {}
        }
    }
}

/// Nur für automatische Tests (WAVELY_TEST_STEPS „shared-demo“): eine gemeinsame Playlist mit
/// Beispieldaten zeigen, ohne Konto und ohne Firebase (nichts wird gespeichert)
pub fn demo(app: &Arc<App>, owner: bool) {
    crate::friends::demo_data(app);
    let song = |id: &str, title: &str, artist: &str| Track {
        source: "youtube".into(),
        id: id.into(),
        title: title.into(),
        artist: Some(artist.into()),
        duration: 200.0,
        ..Default::default()
    };
    let me = Member { uid: "me".into(), name: "Test".into() };
    let lea = Member { uid: "lea".into(), name: "Lea".into() };
    let max = Member { uid: "max".into(), name: "Max".into() };
    let now = now_ms();
    let item = |n: usize, t: Track, by: &Member| Item {
        id: format!("i{n}"),
        added_at: now - (10 - n as u64) * 60_000,
        track: t,
        added_by: by.uid.clone(),
        added_by_name: by.name.clone(),
        pos: n as f64,
    };
    let (owner_member, members) = if owner { (me.clone(), vec![me.clone(), lea.clone()]) } else { (lea.clone(), vec![lea.clone(), me.clone(), max.clone()]) };
    let mut items = vec![
        item(1, song("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen"), &owner_member),
        item(2, song("dQw4w9WgXcQ", "Never Gonna Give You Up", "Rick Astley"), &lea),
        item(3, song("kJQP7kiw5Fk", "Despacito", "Luis Fonsi"), &me),
        item(4, song("9bZkp7q19f0", "Gangnam Style", "PSY"), if owner { &me } else { &max }),
    ];
    sort_items(&mut items);
    let playlist = Playlist {
        id: "shared-demo".into(),
        name: "Roadtrip".into(),
        description: String::new(),
        created_at: now + 1,
        updated_at: now,
        items,
        shared: Some(Shared {
            owner: owner_member.uid.clone(),
            members,
            invited: if owner { vec![max.clone()] } else { Vec::new() },
            mode: MODE_ADD.into(),
            rev: 4,
        }),
    };
    {
        let mut p = app.playlists.lock().unwrap();
        p.me = me;
        p.list.retain(|p| p.id != "shared-demo");
        p.list.insert(0, playlist);
    }
    // Nur anzeigen, nicht speichern (playlists_changed_local würde playlists.json schreiben)
    app.shared_show_nav();
    app.open(PageKind::Playlist("shared-demo".into()));
}

impl App {
    /// Seitenleiste neu (ohne zu speichern; nur für die Demo)
    fn shared_show_nav(self: &Arc<Self>) {
        let (items, counts) = crate::wavely::nav_items(&self.playlists.lock().unwrap());
        self.ui(move |ui| {
            use slint::ComponentHandle;
            let nav = ui.global::<crate::Nav>();
            nav.set_playlists(slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(items))));
            nav.set_playlist_counts(slint::ModelRc::from(std::rc::Rc::new(slint::VecModel::from(counts))));
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::playlists::Playlists;

    fn track(id: &str) -> Track {
        Track { source: "youtube".into(), id: id.into(), title: id.into(), ..Default::default() }
    }

    fn shared_list(me: &str, owner: &str, mode: &str) -> (Playlists, String) {
        let mut p = Playlists::default();
        let id = p.create("Gemeinsam", vec![]);
        p.me = Member { uid: me.into(), name: me.into() };
        let pl = p.list.iter_mut().find(|x| x.id == id).unwrap();
        pl.shared = Some(Shared {
            owner: owner.into(),
            members: vec![Member { uid: owner.into(), name: owner.into() }, Member { uid: me.into(), name: me.into() }],
            mode: mode.into(),
            ..Default::default()
        });
        (p, id)
    }

    fn ids(p: &Playlists, id: &str) -> Vec<String> {
        p.get(id).unwrap().items.iter().map(|i| i.track.id.clone()).collect()
    }

    #[test]
    fn parse_doc_and_items() {
        let v = json!({ "owner": "o", "name": "Mix", "members": ["m", "o"], "names": { "o": "Olga", "m": "Max", "i": "Ina" },
            "invited": ["i", "m"], "mode": "edit", "rev": 7, "createdAt": 5 });
        let (name, s, created) = parse_doc(&v);
        assert_eq!(name, "Mix");
        assert_eq!(created, 5);
        assert_eq!(s.members.iter().map(|m| m.name.as_str()).collect::<Vec<_>>(), ["Olga", "Max"]);
        // Wer schon Mitglied ist, gilt nicht mehr als eingeladen
        assert_eq!(s.invited.len(), 1);
        assert_eq!(s.mode, MODE_EDIT);
        assert_eq!(s.rev, 7);
        let item = Item { id: "x".into(), added_at: 3, track: track("v"), added_by: "o".into(), added_by_name: "Olga".into(), pos: 1.5 };
        let back = parse_item("x", &item_value(&item)).unwrap();
        assert_eq!(back, item);
        assert_eq!(back.track.id, "v");
        // Unbekannte Rechte: nur hinzufügen
        let (_, s, _) = parse_doc(&json!({ "owner": "o", "members": ["o"], "mode": "alles" }));
        assert_eq!(s.mode, MODE_ADD);
    }

    #[test]
    fn local_paths_stay_private() {
        let t = Track { source: "local".into(), id: "C:\\Musik\\a.mp3".into(), path: Some("C:\\Musik\\a.mp3".into()), title: "a".into(), ..Default::default() };
        let v = item_value(&Item { id: "x".into(), track: t, ..Default::default() });
        assert!(!v.to_string().contains("Musik"));
    }

    #[test]
    fn rights() {
        // Nur hinzufügen: Mitglied darf hinzufügen, aber nicht verschieben und nur Eigenes entfernen
        let (mut p, id) = shared_list("me", "owner", MODE_ADD);
        assert_eq!(p.add(&id, vec![track("a"), track("b")]), 2);
        p.list[0].items[0].added_by = "owner".into();
        assert!(!p.can_edit(&id));
        assert!(!p.is_mine(&id));
        assert!(!p.move_item(&id, 0, 2));
        assert!(!p.remove_item(&id, 0));
        assert!(p.remove_item(&id, 1));
        assert_eq!(ids(&p, &id), ["a"]);
        p.rename(&id, "Anders");
        assert_eq!(p.get(&id).unwrap().name, "Gemeinsam");
        // Alles bearbeiten
        let (mut p, id) = shared_list("me", "owner", MODE_EDIT);
        p.add(&id, vec![track("a"), track("b"), track("c")]);
        p.list[0].items[0].added_by = "owner".into();
        assert!(p.move_item(&id, 0, 3));
        assert_eq!(ids(&p, &id), ["b", "c", "a"]);
        assert!(p.remove_item(&id, 2));
        // Eigene Playlists: alles
        let mut own = Playlists::default();
        let pid = own.create("Meine", vec![track("x")]);
        assert!(own.is_mine(&pid) && own.can_edit(&pid) && own.remove_item(&pid, 0));
        assert!(own.ops.is_empty());
    }

    #[test]
    fn ops_and_positions() {
        let (mut p, id) = shared_list("me", "me", MODE_ADD);
        p.add(&id, vec![track("a"), track("b")]);
        p.insert(&id, 1, vec![track("x")]);
        let items = &p.get(&id).unwrap().items;
        assert_eq!(items.iter().map(|i| i.pos).collect::<Vec<_>>(), [1.0, 1.5, 2.0]);
        assert!(items.iter().all(|i| i.added_by == "me" && i.added_by_name == "me"));
        assert_eq!(p.ops.len(), 3);
        // Verschieben: nur der verschobene Eintrag bekommt eine neue Stelle
        p.ops.clear();
        assert!(p.move_item(&id, 0, 3));
        assert_eq!(ids(&p, &id), ["x", "b", "a"]);
        assert_eq!(p.ops, vec![SharedOp::Pos { playlist: id.clone(), item: p.get(&id).unwrap().items[2].id.clone(), pos: 3.0 }]);
        // Gleiche Stellen (z. B. zwei haben gleichzeitig ans Ende gehängt): neu durchzählen
        for item in p.list[0].items.iter_mut() {
            item.pos = 5.0;
        }
        p.ops.clear();
        assert!(p.move_item(&id, 2, 1));
        assert_eq!(ids(&p, &id), ["x", "a", "b"]);
        assert_eq!(p.get(&id).unwrap().items.iter().map(|i| i.pos).collect::<Vec<_>>(), [1.0, 2.0, 3.0]);
        assert_eq!(p.ops.len(), 3);
        // Schreibvorgänge: Hinzufügen + Zähler, Verschieben getrennt + Zähler
        let (main, moves) = op_writes(&id, &p.ops);
        assert!(main.is_empty());
        assert_eq!(moves.len(), 4);
        let add = SharedOp::Add { playlist: id.clone(), item: p.get(&id).unwrap().items[0].clone() };
        let (main, moves) = op_writes(&id, &[add, SharedOp::Rename { playlist: id.clone(), name: "N".into() }]);
        assert_eq!(main.len(), 3);
        assert!(moves.is_empty());
        assert_eq!(main[0]["currentDocument"]["exists"], json!(false));
        assert!(main[2].get("transform").is_some());
    }

    #[test]
    fn merge_from_cloud() {
        // Zwei haben gleichzeitig hinzugefügt: beide Songs bleiben, Reihenfolge nach Stelle/Zeit
        let (mut p, id) = shared_list("me", "owner", MODE_ADD);
        p.add(&id, vec![track("a")]);
        let mine = p.get(&id).unwrap().items[0].clone();
        let theirs = Item { id: "zz".into(), added_at: mine.added_at + 1, track: track("b"), added_by: "owner".into(), added_by_name: "O".into(), pos: mine.pos };
        assert!(p.set_shared_items(&id, vec![theirs.clone(), mine.clone()]));
        assert_eq!(ids(&p, &id), ["a", "b"]);
        assert!(!p.set_shared_items(&id, vec![mine.clone(), theirs.clone()]));
        // Lokale Datei: Pfad von diesem PC bleibt
        let local = Track { source: "local".into(), id: "C:\\a.mp3".into(), path: Some("C:\\a.mp3".into()), title: "x".into(), ..Default::default() };
        p.list[0].items[0].track = local.clone();
        let cloud = Item { track: for_friend(&local), ..mine.clone() };
        p.set_shared_items(&id, vec![cloud, theirs]);
        assert_eq!(p.get(&id).unwrap().items[0].track.path.as_deref(), Some("C:\\a.mp3"));
        // Eigene Playlists ignorieren gemeinsame im Konto-Abgleich
        let remote = Playlist { id: id.clone(), name: "alt".into(), updated_at: u64::MAX, ..Default::default() };
        assert!(!p.apply_remote(vec![(remote, true)]));
        assert!(p.get(&id).is_some());
    }

    /// Schreibvorgänge, wie die App sie schickt, für den Emulator-Test der Regeln
    /// (firebase/test/shared-rest.test.mjs): WAVELY_SHARED_WRITES=<Datei> cargo test shared_writes -- --ignored
    #[test]
    #[ignore]
    fn shared_writes() {
        let Some(out) = std::env::var_os("WAVELY_SHARED_WRITES") else { return };
        let alice = Member { uid: "alice".into(), name: "Alice".into() };
        let bob = Member { uid: "bob".into(), name: "Bob".into() };
        let carol = Member { uid: "carol".into(), name: "Carol".into() };
        let id = "rest1";
        let shared = Shared { owner: "alice".into(), members: vec![alice.clone()], invited: vec![bob.clone()], mode: MODE_ADD.into(), rev: 0 };
        let a1 = Item { id: "a1".into(), added_at: 1, track: track("v1"), added_by: "alice".into(), added_by_name: "Alice".into(), pos: 1.0 };
        let b1 = Item { id: "b1".into(), added_at: 2, track: track("v2"), added_by: "bob".into(), added_by_name: "Bob".into(), pos: 2.0 };
        let b2 = Item { id: "b2".into(), added_by: "alice".into(), ..b1.clone() };
        let pos = |item: &str| SharedOp::Pos { playlist: id.into(), item: item.into(), pos: 0.5 };
        let ops = |o: Vec<SharedOp>| op_writes(id, &o);
        let steps = vec![
            ("alice", "anlegen", vec![create_write(id, "Roadtrip", &shared, 1)], true),
            ("alice", "Songs hochladen", vec![item_write(id, &a1)], true),
            ("bob", "vor dem Annehmen hinzufügen", ops(vec![SharedOp::Add { playlist: id.into(), item: b1.clone() }]).0, false),
            ("bob", "annehmen", vec![join_write(id, &bob)], true),
            ("carol", "ohne Einladung annehmen", vec![join_write(id, &carol)], false),
            ("bob", "hinzufügen (mit Zähler)", ops(vec![SharedOp::Add { playlist: id.into(), item: b1.clone() }]).0, true),
            ("bob", "im Namen anderer hinzufügen", ops(vec![SharedOp::Add { playlist: id.into(), item: b2 }]).0, false),
            ("bob", "verschieben (nur hinzufügen)", ops(vec![pos("a1")]).1, false),
            ("bob", "fremden Song entfernen (nur hinzufügen)", ops(vec![SharedOp::Remove { playlist: id.into(), item: "a1".into() }]).0, false),
            ("bob", "umbenennen", ops(vec![SharedOp::Rename { playlist: id.into(), name: "X".into() }]).0, false),
            ("alice", "umbenennen", ops(vec![SharedOp::Rename { playlist: id.into(), name: "Sommer".into() }]).0, true),
            ("alice", "alles bearbeiten erlauben", vec![field_write(id, json!({ "mode": MODE_EDIT }))], true),
            ("bob", "verschieben (alles bearbeiten)", ops(vec![pos("a1")]).1, true),
            ("bob", "verschieben, Song gibt es nicht", ops(vec![pos("zz")]).1, false),
            ("alice", "carol einladen", vec![invite_write(id, &carol)], true),
            ("carol", "ablehnen", vec![remove_write(id, "invited", "carol")], true),
            ("bob", "fremden Song entfernen (alles bearbeiten)", ops(vec![SharedOp::Remove { playlist: id.into(), item: "a1".into() }]).0, true),
            ("bob", "austreten", vec![remove_write(id, "members", "bob")], true),
            ("bob", "nach Austritt hinzufügen", ops(vec![SharedOp::Add { playlist: id.into(), item: Item { id: "b3".into(), ..b1.clone() } }]).0, false),
            ("alice", "bob wieder einladen", vec![invite_write(id, &bob)], true),
            ("bob", "wieder annehmen", vec![join_write(id, &bob)], true),
            ("alice", "bob entfernen", vec![remove_write(id, "members", "bob"), remove_write(id, "invited", "bob")], true),
        ];
        let json: Vec<Value> = steps.into_iter().map(|(uid, name, writes, ok)| json!({ "uid": uid, "name": name, "writes": writes, "ok": ok })).collect();
        std::fs::write(out, serde_json::to_string_pretty(&json).unwrap()).unwrap();
    }

    #[test]
    fn texts() {
        assert_eq!(names_text(&["Lea".into()]), "Lea");
        assert_eq!(names_text(&["Lea".into(), "Max".into(), "Tom".into()]), "Lea, Max und Tom");
        let item = Item { added_by: "u".into(), added_by_name: "Lea".into(), ..Default::default() };
        assert_eq!(added_by_text(&item, "me"), "Hinzugefügt von Lea");
        assert_eq!(added_by_text(&item, "u"), "Hinzugefügt von dir");
        assert_eq!(added_by_text(&Item::default(), "u"), "");
    }
}
