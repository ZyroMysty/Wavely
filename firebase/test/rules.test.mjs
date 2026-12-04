// Tests für firebase/firestore.rules (Freunde, Aktivität, Nachrichten, Blockieren) im lokalen
// Firebase-Emulator – berührt das echte Projekt nicht (Fantasie-Projekt „demo-wavely“).
//
// Einmalig in einem leeren Ordner:  npm i firebase-tools @firebase/rules-unit-testing firebase
// Dann dort (firebase.json aus diesem Ordner daneben legen):
//   npx firebase emulators:exec --only firestore --project demo-wavely "node rules.test.mjs <Pfad>/firebase/firestore.rules"
import { readFileSync } from 'node:fs';
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';
import { doc, getDoc, setDoc, deleteDoc, updateDoc, collection, query, where, getDocs, writeBatch } from 'firebase/firestore';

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

// Freundschaft beenden
await t('freundschaft: Dritte beenden nicht', assertFails(deleteDoc(doc(C, 'friendships/alice_bob'))));
await t('freundschaft: bob beendet', assertSucceeds(deleteDoc(doc(B, 'friendships/alice_bob'))));
await t('aktivität: nach Ende nicht mehr lesbar', assertFails(getDoc(doc(B, 'activity/alice'))));
await t('song: nach Ende nicht mehr', assertFails(setDoc(doc(A, 'inbox/m7'), song)));

// Bisherige Regeln unverändert
await t('alt: eigener Verlauf', assertSucceeds(setDoc(doc(A, 'users/alice/plays/x'), { t: 1 })));
await t('alt: fremder Verlauf nicht', assertFails(getDoc(doc(B, 'users/alice/plays/x'))));

console.log(`\n${passed} ok, ${failed} fehlgeschlagen`);
await env.cleanup();
process.exit(failed ? 1 : 0);
