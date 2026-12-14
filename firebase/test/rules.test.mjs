// Tests für firebase/firestore.rules (Freunde, Aktivität, Nachrichten, Blockieren, Punkte, gemeinsame Playlists) im lokalen
// Firebase-Emulator – berührt das echte Projekt nicht (Fantasie-Projekt „demo-wavely“).
//
// Einmalig in einem leeren Ordner:  npm i firebase-tools @firebase/rules-unit-testing firebase
// Dann dort (firebase.json aus diesem Ordner daneben legen):
//   npx firebase emulators:exec --only firestore --project demo-wavely "node rules.test.mjs <Pfad>/firebase/firestore.rules"
import { readFileSync } from 'node:fs';
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import { doc, getDoc, setDoc, deleteDoc, updateDoc, collection, query, where, getDocs, writeBatch, arrayUnion, arrayRemove, increment } from 'firebase/firestore';

const env = await initializeTestEnvironment({
  projectId: 'demo-wavely',
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8089 },
});
const db = (uid) => env.authenticatedContext(uid).firestore();
const anon = env.unauthenticatedContext().firestore();
let failed = 0, passed = 0;
async function t(name, p) {
  try { await p; passed++; console.log('ok   ', name); } catch (e) { failed++; console.log('FAIL ', name, '-', e.message.split('\n')[0]); }
}
const A = db('alice'), B = db('bob'), C = db('carol');

// Freundescodes
await t('code: eigener Code anlegen', assertSucceeds(setDoc(doc(A, 'friendcodes/AAAABBBB'), { uid: 'alice', name: 'Alice' })));
await t('code: fremder kann abrufen', assertSucceeds(getDoc(doc(B, 'friendcodes/AAAABBBB'))));
await t('code: nicht vorhandener Code abrufbar (leer)', assertSucceeds(getDoc(doc(B, 'friendcodes/ZZZZZZZZ'))));
await t('code: ohne Anmeldung nicht', assertFails(getDoc(doc(anon, 'friendcodes/AAAABBBB'))));
await t('code: auflisten verboten', assertFails(getDocs(collection(B, 'friendcodes'))));
await t('code: für andere UID anlegen verboten', assertFails(setDoc(doc(B, 'friendcodes/CCCCDDDD'), { uid: 'alice', name: 'X' })));
await t('code: fremden Code übernehmen verboten', assertFails(setDoc(doc(B, 'friendcodes/AAAABBBB'), { uid: 'bob', name: 'Bob' })));
await t('code: Name ändern (Inhaber)', assertSucceeds(setDoc(doc(A, 'friendcodes/AAAABBBB'), { uid: 'alice', name: 'Alice2' })));
await t('code: falsche Länge verboten', assertFails(setDoc(doc(A, 'friendcodes/SHORT'), { uid: 'alice', name: 'A' })));

// Anfragen
const req = (from, to, extra = {}) => ({ kind: 'request', from, fromName: from, to, toName: to, at: 1, ...extra });
await t('anfrage: alice → bob', assertSucceeds(setDoc(doc(A, 'inbox/req_alice_bob'), req('alice', 'bob'))));
await t('anfrage: falsche ID verboten', assertFails(setDoc(doc(A, 'inbox/req_alice_xyz'), req('alice', 'bob'))));
await t('anfrage: im Namen anderer verboten', assertFails(setDoc(doc(C, 'inbox/req_alice_carol2'), req('alice', 'carol2'))));
await t('anfrage: an sich selbst verboten', assertFails(setDoc(doc(A, 'inbox/req_alice_alice'), req('alice', 'alice'))));
await t('anfrage: unbekanntes Feld verboten', assertFails(setDoc(doc(C, 'inbox/req_carol_bob'), req('carol', 'bob', { evil: 1 }))));
await t('anfrage: ändern verboten', assertFails(updateDoc(doc(A, 'inbox/req_alice_bob'), { at: 2 })));
await t('anfrage: Empfänger sieht sie (Abfrage to==bob)', assertSucceeds(getDocs(query(collection(B, 'inbox'), where('to', '==', 'bob')))));
await t('anfrage: Absender sieht eigene (from==alice, kind==request)', assertSucceeds(getDocs(query(collection(A, 'inbox'), where('from', '==', 'alice'), where('kind', '==', 'request')))));
await t('anfrage: Fremde sehen sie nicht (Abfrage to==bob)', assertFails(getDocs(query(collection(C, 'inbox'), where('to', '==', 'bob')))));
await t('anfrage: Fremde lesen nicht einzeln', assertFails(getDoc(doc(C, 'inbox/req_alice_bob'))));
await t('anfrage: Song an Nicht-Freund verboten', assertFails(setDoc(doc(A, 'inbox/s1'), { kind: 'song', from: 'alice', fromName: 'A', to: 'bob', at: 1, track: { id: 'x' } })));

// Freundschaft
const ship = (a, b) => ({ members: [a, b], names: { [a]: a, [b]: b }, since: 1 });
await t('freundschaft: Fremde (ohne Anfrage) verboten', assertFails(setDoc(doc(C, 'friendships/alice_carol'), ship('alice', 'carol'))));
await t('freundschaft: Anfragende selbst darf nicht annehmen', assertFails(setDoc(doc(A, 'friendships/alice_bob'), ship('alice', 'bob'))));
await t('freundschaft: Dritte darf nicht annehmen', assertFails(setDoc(doc(C, 'friendships/alice_bob'), ship('alice', 'bob'))));
await t('freundschaft: unsortiert verboten', assertFails(setDoc(doc(B, 'friendships/bob_alice'), ship('bob', 'alice'))));
{
  const batch = writeBatch(B);
  batch.set(doc(B, 'friendships/alice_bob'), ship('alice', 'bob'));
  batch.delete(doc(B, 'inbox/req_alice_bob'));
  await t('freundschaft: bob nimmt an (Freundschaft + Anfrage löschen in einem Schritt)', assertSucceeds(batch.commit()));
}
await t('freundschaft: ändern verboten', assertFails(updateDoc(doc(A, 'friendships/alice_bob'), { since: 5 })));
await t('freundschaft: alice sieht ihre (array-contains)', assertSucceeds(getDocs(query(collection(A, 'friendships'), where('members', 'array-contains', 'alice')))));
await t('freundschaft: carol sieht fremde nicht', assertFails(getDocs(query(collection(C, 'friendships'), where('members', 'array-contains', 'alice')))));
await t('freundschaft: carol liest nicht einzeln', assertFails(getDoc(doc(C, 'friendships/alice_bob'))));
await t('anfrage: unter Freunden nicht nötig (verboten)', assertFails(setDoc(doc(A, 'inbox/req_alice_bob'), req('alice', 'bob'))));

// Aktivität
const act = { name: 'Alice', seen: 1, track: { source: 'youtube', id: 'v', title: 'T' }, playing: true, position: 3, at: 1, room: null };
await t('aktivität: eigene schreiben', assertSucceeds(setDoc(doc(A, 'activity/alice'), act)));
await t('aktivität: mit Raum-Code', assertSucceeds(setDoc(doc(A, 'activity/alice'), { ...act, room: 'ABC234' })));
await t('aktivität: unbekanntes Feld verboten', assertFails(setDoc(doc(A, 'activity/alice'), { ...act, email: 'x' })));
await t('aktivität: fremde schreiben verboten', assertFails(setDoc(doc(B, 'activity/alice'), act)));
await t('aktivität: Freund liest', assertSucceeds(getDoc(doc(B, 'activity/alice'))));
await t('aktivität: Fremde lesen nicht', assertFails(getDoc(doc(C, 'activity/alice'))));
await t('aktivität: ohne Anmeldung nicht', assertFails(getDoc(doc(anon, 'activity/alice'))));
await t('aktivität: Freund liest fehlendes Dokument (offline)', assertSucceeds(getDoc(doc(A, 'activity/bob'))));
await t('aktivität: auflisten verboten (Fremde)', assertFails(getDocs(collection(C, 'activity'))));

// Nachrichten unter Freunden
const song = { kind: 'song', from: 'alice', fromName: 'Alice', to: 'bob', at: 2, track: { source: 'youtube', id: 'v', title: 'T' } };
await t('song: an Freund', assertSucceeds(setDoc(doc(A, 'inbox/m1'), song)));
await t('song: req_-ID für Song verboten', assertFails(setDoc(doc(A, 'inbox/req_alice_bob'), song)));
await t('song: an Nicht-Freund verboten', assertFails(setDoc(doc(A, 'inbox/m2'), { ...song, to: 'carol' })));
const tracks = (n) => Array.from({ length: n }, (_, i) => ({ id: 'v' + i }));
await t('playlist: 300 Songs', assertSucceeds(setDoc(doc(A, 'inbox/m3'), { kind: 'playlist', from: 'alice', fromName: 'Alice', to: 'bob', at: 3, playlist: { name: 'P', tracks: tracks(300) } })));
await t('playlist: 301 Songs verboten', assertFails(setDoc(doc(A, 'inbox/m4'), { kind: 'playlist', from: 'alice', fromName: 'Alice', to: 'bob', at: 3, playlist: { name: 'P', tracks: tracks(301) } })));
await t('einladung: an Freund', assertSucceeds(setDoc(doc(A, 'inbox/m5'), { kind: 'invite', from: 'alice', fromName: 'Alice', to: 'bob', at: 4, room: 'ABC234' })));
await t('einladung: falscher Code verboten', assertFails(setDoc(doc(A, 'inbox/m6'), { kind: 'invite', from: 'alice', fromName: 'Alice', to: 'bob', at: 4, room: 'X' })));
await t('nachricht: Empfänger löscht', assertSucceeds(deleteDoc(doc(B, 'inbox/m1'))));
await t('nachricht: Dritte löschen nicht', assertFails(deleteDoc(doc(C, 'inbox/m3'))));

// Blockieren
await t('block: eigene Liste schreiben', assertSucceeds(setDoc(doc(B, 'users/bob/blocks/carol'), { uid: 'carol', name: 'Carol', at: 1 })));
await t('block: Blockierte kann nicht anfragen', assertFails(setDoc(doc(C, 'inbox/req_carol_bob'), req('carol', 'bob'))));
await t('block: Blockierte sieht Liste nicht', assertFails(getDoc(doc(C, 'users/bob/blocks/carol'))));
await t('block: andere dürfen weiter anfragen', assertSucceeds(setDoc(doc(C, 'inbox/req_carol_alice'), req('carol', 'alice'))));

// Punkte (Rangliste)
const score = { name: 'Alice', week: 140, weekKey: 20794, month: 300, monthKey: 202612, total: 2210, at: 1 };
await t('punkte: eigenen Stand schreiben', assertSucceeds(setDoc(doc(A, 'scores/alice'), score)));
await t('punkte: fremden Stand schreiben verboten', assertFails(setDoc(doc(B, 'scores/alice'), score)));
await t('punkte: unbekanntes Feld verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, bonus: 1 })));
await t('punkte: negative Punkte verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, week: -5 })));
await t('punkte: unmögliche Woche verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, week: 7501, month: 7501, total: 9000 })));
await t('punkte: volle Woche mit Challenge-Bonus', assertSucceeds(setDoc(doc(A, 'scores/alice'), { ...score, week: 7500, month: 7500, total: 9000 })));
await t('punkte: voller Monat mit Challenge-Bonus', assertSucceeds(setDoc(doc(A, 'scores/alice'), { ...score, week: 7500, month: 34000, total: 40000 })));
await t('punkte: unmöglicher Monat verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, week: 7500, month: 34001, total: 40000 })));
await t('punkte: Woche größer als gesamt verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, total: 100 })));
await t('punkte: Kommazahl verboten', assertFails(setDoc(doc(A, 'scores/alice'), { ...score, week: 1.5 })));
await t('punkte: Freund liest', assertSucceeds(getDoc(doc(B, 'scores/alice'))));
await t('punkte: ich lese', assertSucceeds(getDoc(doc(A, 'scores/alice'))));
await t('punkte: Fremde lesen nicht', assertFails(getDoc(doc(C, 'scores/alice'))));
await t('punkte: ohne Anmeldung nicht', assertFails(getDoc(doc(anon, 'scores/alice'))));
await t('punkte: auflisten verboten (Fremde)', assertFails(getDocs(collection(C, 'scores'))));
await t('punkte: Freund liest fehlendes Dokument', assertSucceeds(getDoc(doc(A, 'scores/bob'))));
await t('punkte: eigene Buchungen', assertSucceeds(setDoc(doc(A, 'users/alice/points/ns_x'), { id: 'ns_x', reason: 'new_song', amount: 10, at: 1 })));
await t('punkte: fremde Buchungen nicht lesbar', assertFails(getDoc(doc(B, 'users/alice/points/ns_x'))));
await t('punkte: Freund löscht meinen Stand nicht', assertFails(deleteDoc(doc(B, 'scores/alice'))));

// Gemeinsame Playlists (alice besitzt, bob ist eingeladen, carol ist fremd)
{
  const SP = 'sharedPlaylists/sp1';
  const base = { owner: 'alice', name: 'Roadtrip', members: ['alice'], names: { alice: 'Alice', bob: 'Bob' }, invited: ['bob'], mode: 'add', rev: 0, createdAt: 1 };
  const item = (by, extra = {}) => ({ track: { source: 'youtube', id: 'v', title: 'T' }, addedBy: by, addedByName: by, addedAt: 1, pos: 1.5, ...extra });
  const withRev = (db, writes) => { const b = writeBatch(db); writes(b); b.update(doc(db, SP), { rev: increment(1) }); return b.commit(); };
  await t('gemeinsam: als jemand anders anlegen verboten', assertFails(setDoc(doc(B, SP), base)));
  await t('gemeinsam: mit fremden Mitgliedern anlegen verboten', assertFails(setDoc(doc(A, SP), { ...base, members: ['alice', 'carol'] })));
  await t('gemeinsam: unbekanntes Feld verboten', assertFails(setDoc(doc(A, SP), { ...base, evil: 1 })));
  await t('gemeinsam: unbekannte Rechte verboten', assertFails(setDoc(doc(A, SP), { ...base, mode: 'alles' })));
  await t('gemeinsam: alice legt an (bob eingeladen)', assertSucceeds(setDoc(doc(A, SP), base)));
  await t('gemeinsam: alice lädt Songs hoch', assertSucceeds(setDoc(doc(A, SP + '/items/a1'), item('alice', { pos: 1 }))));
  await t('gemeinsam: Einladung über inbox an Freund', assertSucceeds(setDoc(doc(A, 'inbox/sh1'), { kind: 'shared', from: 'alice', fromName: 'Alice', to: 'bob', at: 3, shared: { id: 'sp1', name: 'Roadtrip' } })));
  await t('gemeinsam: Einladung an Nicht-Freund verboten', assertFails(setDoc(doc(A, 'inbox/sh2'), { kind: 'shared', from: 'alice', fromName: 'Alice', to: 'carol', at: 3, shared: { id: 'sp1', name: 'R' } })));
  await t('gemeinsam: Einladung ohne ID verboten', assertFails(setDoc(doc(A, 'inbox/sh3'), { kind: 'shared', from: 'alice', fromName: 'Alice', to: 'bob', at: 3, shared: 'sp1' })));
  await t('gemeinsam: Eingeladener liest Playlist', assertSucceeds(getDoc(doc(B, SP))));
  await t('gemeinsam: Eingeladener liest Songs noch nicht', assertFails(getDoc(doc(B, SP + '/items/a1'))));
  await t('gemeinsam: Eingeladener fügt noch nichts hinzu', assertFails(setDoc(doc(B, SP + '/items/b0'), item('bob'))));
  await t('gemeinsam: Fremde lesen nicht', assertFails(getDoc(doc(C, SP))));
  await t('gemeinsam: Fremde lesen Songs nicht', assertFails(getDoc(doc(C, SP + '/items/a1'))));
  await t('gemeinsam: Fremde treten nicht bei', assertFails(updateDoc(doc(C, SP), { members: arrayUnion('carol'), 'names.carol': 'Carol' })));
  await t('gemeinsam: beim Annehmen niemand anderen mitbringen', assertFails(updateDoc(doc(B, SP), { members: arrayUnion('bob', 'carol'), invited: arrayRemove('bob'), 'names.bob': 'Bob' })));
  await t('gemeinsam: beim Annehmen keine Rechte ändern', assertFails(updateDoc(doc(B, SP), { members: arrayUnion('bob'), invited: arrayRemove('bob'), 'names.bob': 'Bob', mode: 'edit' })));
  await t('gemeinsam: beim Annehmen fremde Namen nicht ändern', assertFails(updateDoc(doc(B, SP), { members: arrayUnion('bob'), invited: arrayRemove('bob'), 'names.bob': 'Bob', 'names.alice': 'X' })));
  await t('gemeinsam: bob nimmt an', assertSucceeds(updateDoc(doc(B, SP), { members: arrayUnion('bob'), invited: arrayRemove('bob'), 'names.bob': 'Bobby' })));
  await t('gemeinsam: Mitglied liest Songs', assertSucceeds(getDocs(collection(B, SP + '/items'))));
  await t('gemeinsam: Mitglied findet seine Playlists (array-contains)', assertSucceeds(getDocs(query(collection(B, 'sharedPlaylists'), where('members', 'array-contains', 'bob')))));
  await t('gemeinsam: Fremde finden sie nicht', assertFails(getDocs(query(collection(C, 'sharedPlaylists'), where('members', 'array-contains', 'alice')))));
  await t('gemeinsam: bob fügt Song hinzu (mit Zähler)', assertSucceeds(withRev(B, (b) => b.set(doc(B, SP + '/items/b1'), item('bob')))));
  await t('gemeinsam: Song im Namen anderer verboten', assertFails(setDoc(doc(B, SP + '/items/b2'), item('alice'))));
  await t('gemeinsam: Song mit unbekanntem Feld verboten', assertFails(setDoc(doc(B, SP + '/items/b3'), item('bob', { evil: 1 }))));
  await t('gemeinsam: Zähler um 2 verboten', assertFails(updateDoc(doc(B, SP), { rev: increment(2) })));
  await t('gemeinsam: Zähler um 1 erlaubt', assertSucceeds(updateDoc(doc(B, SP), { rev: increment(1) })));
  await t('gemeinsam: Fremde zählen nicht', assertFails(updateDoc(doc(C, SP), { rev: increment(1) })));
  // Nur hinzufügen
  await t('nur hinzufügen: Mitglied verschiebt nicht', assertFails(updateDoc(doc(B, SP + '/items/a1'), { pos: 9 })));
  await t('nur hinzufügen: Mitglied entfernt fremden Song nicht', assertFails(deleteDoc(doc(B, SP + '/items/a1'))));
  await t('nur hinzufügen: Mitglied entfernt eigenen Song', assertSucceeds(withRev(B, (b) => b.delete(doc(B, SP + '/items/b1')))));
  await t('gemeinsam: Mitglied benennt nicht um', assertFails(updateDoc(doc(B, SP), { name: 'Meins' })));
  await t('gemeinsam: Mitglied ändert Rechte nicht', assertFails(updateDoc(doc(B, SP), { mode: 'edit' })));
  await t('gemeinsam: Mitglied entfernt Besitzer nicht', assertFails(updateDoc(doc(B, SP), { members: arrayRemove('alice') })));
  await t('gemeinsam: Mitglied lädt nicht ein', assertFails(updateDoc(doc(B, SP), { invited: arrayUnion('carol'), 'names.carol': 'Carol' })));
  await t('gemeinsam: Besitzer verschiebt', assertSucceeds(withRev(A, (b) => b.update(doc(A, SP + '/items/a1'), { pos: 3 }))));
  // Alles bearbeiten
  await t('gemeinsam: Besitzer stellt „alles bearbeiten“ ein', assertSucceeds(updateDoc(doc(A, SP), { mode: 'edit' })));
  await t('alles bearbeiten: Mitglied verschiebt', assertSucceeds(withRev(B, (b) => b.update(doc(B, SP + '/items/a1'), { pos: 0.5 }))));
  await t('alles bearbeiten: Song selbst ändern verboten', assertFails(updateDoc(doc(B, SP + '/items/a1'), { addedBy: 'bob' })));
  await t('alles bearbeiten: Mitglied entfernt fremden Song', assertSucceeds(deleteDoc(doc(B, SP + '/items/a1'))));
  await t('alles bearbeiten: Rechte bleiben beim Besitzer', assertFails(updateDoc(doc(B, SP), { mode: 'add' })));
  // Mitglieder verwalten
  await t('gemeinsam: Besitzer gibt nicht ab', assertFails(updateDoc(doc(A, SP), { owner: 'bob' })));
  await t('gemeinsam: Besitzer lädt carol ein', assertSucceeds(updateDoc(doc(A, SP), { invited: arrayUnion('carol'), 'names.carol': 'Carol' })));
  await t('gemeinsam: carol lehnt ab', assertSucceeds(updateDoc(doc(C, SP), { invited: arrayRemove('carol') })));
  await t('gemeinsam: nach Ablehnen nicht mehr lesbar', assertFails(getDoc(doc(C, SP))));
  await t('gemeinsam: Besitzer entfernt bob', assertSucceeds(updateDoc(doc(A, SP), { members: arrayRemove('bob'), invited: arrayRemove('bob') })));
  await t('gemeinsam: Entfernter liest Songs nicht mehr', assertFails(getDocs(collection(B, SP + '/items'))));
  await t('gemeinsam: Entfernter fügt nichts hinzu', assertFails(setDoc(doc(B, SP + '/items/b9'), item('bob'))));
  await t('gemeinsam: Entfernter tritt nicht selbst wieder bei', assertFails(updateDoc(doc(B, SP), { members: arrayUnion('bob') })));
  await t('gemeinsam: Besitzer lädt bob wieder ein', assertSucceeds(updateDoc(doc(A, SP), { invited: arrayUnion('bob') })));
  await t('gemeinsam: bob nimmt wieder an', assertSucceeds(updateDoc(doc(B, SP), { members: arrayUnion('bob'), invited: arrayRemove('bob'), 'names.bob': 'Bob' })));
  await t('gemeinsam: Besitzer tritt nicht aus (nur beenden)', assertFails(updateDoc(doc(A, SP), { members: arrayRemove('alice') })));
  await t('gemeinsam: bob tritt aus', assertSucceeds(updateDoc(doc(B, SP), { members: arrayRemove('bob') })));
  await t('gemeinsam: nach Austritt nicht mehr lesbar', assertFails(getDoc(doc(B, SP))));
  await t('gemeinsam: Mitglied löscht Playlist nicht', assertFails(deleteDoc(doc(C, SP))));
  await setDoc(doc(A, SP + '/items/a2'), item('alice'));
  {
    const batch = writeBatch(A);
    batch.delete(doc(A, SP + '/items/a2'));
    batch.delete(doc(A, SP));
    await t('gemeinsam: Besitzer beendet (Songs und Playlist in einem Schritt)', assertSucceeds(batch.commit()));
  }
}

// Freundschaft beenden
await t('freundschaft: Dritte beenden nicht', assertFails(deleteDoc(doc(C, 'friendships/alice_bob'))));
await t('freundschaft: bob beendet', assertSucceeds(deleteDoc(doc(B, 'friendships/alice_bob'))));
await t('aktivität: nach Ende nicht mehr lesbar', assertFails(getDoc(doc(B, 'activity/alice'))));
await t('song: nach Ende nicht mehr', assertFails(setDoc(doc(A, 'inbox/m7'), song)));
await t('punkte: nach Ende nicht mehr lesbar', assertFails(getDoc(doc(B, 'scores/alice'))));
await t('punkte: eigenen Stand löschen', assertSucceeds(deleteDoc(doc(A, 'scores/alice'))));

// Bisherige Regeln unverändert
await t('alt: eigener Verlauf', assertSucceeds(setDoc(doc(A, 'users/alice/plays/x'), { t: 1 })));
await t('alt: fremder Verlauf nicht', assertFails(getDoc(doc(B, 'users/alice/plays/x'))));

console.log(`\n${passed} ok, ${failed} fehlgeschlagen`);
await env.cleanup();
process.exit(failed ? 1 : 0);
