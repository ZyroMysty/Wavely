// Tests für firebase/database.rules.json (Zusammen hören) im lokalen Firebase-Emulator – berührt
// das echte Projekt nicht (Fantasie-Projekt „demo-wavely“).
//
// Einmalig in einem leeren Ordner:  npm i firebase-tools @firebase/rules-unit-testing firebase
// Dann dort (firebase.json aus diesem Ordner daneben legen):
//   npx firebase emulators:exec --only database --project demo-wavely "node database.rules.test.mjs <Pfad>/firebase/database.rules.json"
import { readFileSync } from 'node:fs';
import { initializeTestEnvironment, assertSucceeds, assertFails } from '@firebase/rules-unit-testing';

const env = await initializeTestEnvironment({
  projectId: 'demo-wavely',
  database: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 9000 },
});
const db = (uid) => env.authenticatedContext(uid).database();
const anon = env.unauthenticatedContext().database();
let failed = 0, passed = 0;
async function t(name, p) {
  try { await p; passed++; console.log('ok   ', name); } catch (e) { failed++; console.log('FAIL ', name, '-', String(e.message).split('\n')[0]); }
}
const A = db('alice'), B = db('bob'), C = db('carol');
const TS = { '.sv': 'timestamp' };
const room = (host, name = host) => ({
  host, hostName: name, perms: { add: true, control: false, order: false }, hostSeen: TS,
  state: { key: 'youtube:x', playing: true, position: 1.5, at: 1, seq: 1, track: { source: 'youtube', id: 'x', title: 'X' } },
  queue: { start: 0, items: [{ source: 'youtube', id: 'x', title: 'X' }] },
});

// Uhrzeitabgleich
await t('clock: eigene Server-Zeit schreiben', assertSucceeds(A.ref('clock/alice').set(TS)));
await t('clock: eigene lesen', assertSucceeds(A.ref('clock/alice').once('value')));
await t('clock: erfundene Zeit verboten', assertFails(A.ref('clock/alice').set(12345)));
await t('clock: fremde schreiben verboten', assertFails(B.ref('clock/alice').set(TS)));
await t('clock: fremde lesen verboten', assertFails(B.ref('clock/alice').once('value')));
await t('clock: ohne Anmeldung verboten', assertFails(anon.ref('clock/alice').set(TS)));

// Raum anlegen
await t('raum: ohne Anmeldung anlegen verboten', assertFails(anon.ref('rooms/AAAAAA').set(room('alice'))));
await t('raum: für andere UID anlegen verboten', assertFails(B.ref('rooms/AAAAAA').set(room('alice'))));
await t('raum: falscher Code verboten', assertFails(A.ref('rooms/abc').set(room('alice'))));
await t('raum: ohne hostName verboten', assertFails(A.ref('rooms/AAAAAB').set({ host: 'alice' })));
await t('raum: unbekanntes Feld verboten', assertFails(A.ref('rooms/AAAAAB').set({ ...room('alice'), evil: 1 })));
await t('raum: Gastgeber legt an', assertSucceeds(A.ref('rooms/AAAAAA').set(room('alice', 'Alice'))));
await t('raum: fremden Raum überschreiben verboten', assertFails(B.ref('rooms/AAAAAA').set(room('bob'))));
await t('raum: Räume auflisten verboten', assertFails(B.ref('rooms').once('value')));
await t('raum: ohne Anmeldung lesen verboten', assertFails(anon.ref('rooms/AAAAAA').once('value')));
await t('raum: angemeldet lesen', assertSucceeds(B.ref('rooms/AAAAAA').once('value')));

// Nur der Gastgeber schreibt den Stand
await t('stand: Gastgeber schreibt', assertSucceeds(A.ref('rooms/AAAAAA/state').set({ key: 'youtube:y', playing: false, position: 3, at: 2, seq: 2 })));
await t('stand: Gast schreibt verboten', assertFails(B.ref('rooms/AAAAAA/state/playing').set(true)));
await t('warteschlange: Gast schreibt verboten', assertFails(B.ref('rooms/AAAAAA/queue').set({ start: 0, items: [] })));
await t('rechte: Gast schaltet sich frei verboten', assertFails(B.ref('rooms/AAAAAA/perms/control').set(true)));
await t('rechte: Gastgeber schaltet', assertSucceeds(A.ref('rooms/AAAAAA/perms').set({ add: true, control: true, order: false })));
await t('rechte: kein Wahrheitswert verboten', assertFails(A.ref('rooms/AAAAAA/perms/add').set('ja')));
await t('gastgeber: Raum übertragen verboten', assertFails(A.ref('rooms/AAAAAA/host').set('bob')));
await t('gastgeber: hostSeen', assertSucceeds(A.ref('rooms/AAAAAA').update({ hostSeen: TS })));

// Mitglieder schreiben nur ihren eigenen Eintrag
await t('mitglied: eigener Eintrag', assertSucceeds(B.ref('rooms/AAAAAA/members/bob').set({ name: 'Bob', mode: 'listen', lastSeen: TS })));
await t('mitglied: Fernbedienung', assertSucceeds(C.ref('rooms/AAAAAA/members/carol').set({ name: 'Carol', mode: 'remote', lastSeen: TS })));
await t('mitglied: Modus wechseln', assertSucceeds(B.ref('rooms/AAAAAA/members/bob').update({ mode: 'remote' })));
await t('mitglied: lastSeen auffrischen', assertSucceeds(B.ref('rooms/AAAAAA/members/bob').update({ lastSeen: TS })));
await t('mitglied: falscher Modus verboten', assertFails(B.ref('rooms/AAAAAA/members/bob').update({ mode: 'admin' })));
await t('mitglied: lastSeen in der Zukunft verboten', assertFails(B.ref('rooms/AAAAAA/members/bob').update({ lastSeen: Date.now() + 3_600_000 })));
await t('mitglied: unbekanntes Feld verboten', assertFails(B.ref('rooms/AAAAAA/members/bob').update({ evil: 1 })));
await t('mitglied: fremden Eintrag schreiben verboten', assertFails(B.ref('rooms/AAAAAA/members/carol').set({ name: 'X', mode: 'listen' })));
await t('mitglied: fremden Eintrag löschen verboten', assertFails(B.ref('rooms/AAAAAA/members/carol').remove()));
await t('mitglied: in nicht vorhandenen Raum verboten', assertFails(B.ref('rooms/ZZZZZZ/members/bob').set({ name: 'Bob', mode: 'listen' })));
await t('gastgeber: räumt Mitglieder auf', assertSucceeds(A.ref('rooms/AAAAAA/members/zoe').remove()));

// Befehle: nur eigene, nur als Mitglied
await t('befehl: Mitglied schickt', assertSucceeds(B.ref('rooms/AAAAAA/commands/bob').push({ type: 'play', at: TS })));
await t('befehl: im Namen anderer verboten', assertFails(B.ref('rooms/AAAAAA/commands/carol').push({ type: 'play' })));
await t('befehl: ohne type verboten', assertFails(B.ref('rooms/AAAAAA/commands/bob').push({ position: 3 })));
await t('befehl: Nichtmitglied verboten', assertFails(db('dave').ref('rooms/AAAAAA/commands/dave').push({ type: 'play' })));
await t('befehl: Gastgeber liest', assertSucceeds(A.ref('rooms/AAAAAA/commands').once('value')));
await t('befehl: Gastgeber löscht', assertSucceeds(A.ref('rooms/AAAAAA/commands/bob').remove()));
await t('befehl: Mitglied räumt eigene auf', assertSucceeds(C.ref('rooms/AAAAAA/commands/carol').remove()));

// Verlassen und Beenden
await t('mitglied: eigenen Eintrag löschen', assertSucceeds(C.ref('rooms/AAAAAA/members/carol').remove()));
await t('raum: Gast löscht Raum verboten', assertFails(B.ref('rooms/AAAAAA').remove()));
await t('raum: Gastgeber beendet', assertSucceeds(A.ref('rooms/AAAAAA').remove()));
await t('raum: Code danach neu vergeben', assertSucceeds(B.ref('rooms/AAAAAA').set(room('bob'))));

await env.cleanup();
console.log(`\n${passed} ok, ${failed} fehlgeschlagen`);
process.exit(failed ? 1 : 0);
