// Gemeinsame Playlists: die Schreibvorgänge, wie Wavely sie über die Firestore-REST-API schickt
// (Transforms für Mitglieder und Zähler, names.`uid`, Vorbedingungen), gegen die Regeln im Emulator.
//
// Schreibvorgänge aus dem Rust-Code erzeugen (in native/):
//   WAVELY_SHARED_WRITES=<Pfad>/writes.json cargo test shared_writes -- --ignored
// Dann (wie rules.test.mjs):
//   npx firebase emulators:exec --only firestore --project demo-wavely "node shared-rest.test.mjs <Pfad>/firebase/firestore.rules <Pfad>/writes.json"
import { readFileSync } from 'node:fs';
import { initializeTestEnvironment } from '@firebase/rules-unit-testing';
import { doc, setDoc } from 'firebase/firestore';

const PROJECT = 'demo-wavely';
const env = await initializeTestEnvironment({
  projectId: PROJECT,
  firestore: { rules: readFileSync(process.argv[2], 'utf8'), host: '127.0.0.1', port: 8089 },
});
// Freundschaften wie im echten Ablauf (für die Einladung über inbox, hier nicht nötig – nur der Vollständigkeit halber)
await env.withSecurityRulesDisabled(async (ctx) => {
  await setDoc(doc(ctx.firestore(), 'friendships/alice_bob'), { members: ['alice', 'bob'], names: {}, since: 1 });
});

// Unsigniertes Token, wie es der Emulator annimmt
const b64 = (o) => Buffer.from(JSON.stringify(o)).toString('base64url');
const token = (uid) => `${b64({ alg: 'none', typ: 'JWT' })}.${b64({
  iss: `https://securetoken.google.com/${PROJECT}`, aud: PROJECT, sub: uid, user_id: uid,
  iat: Math.floor(Date.now() / 1000), exp: Math.floor(Date.now() / 1000) + 3600, auth_time: 1,
  firebase: { sign_in_provider: 'password', identities: {} },
})}.`;

const steps = JSON.parse(readFileSync(process.argv[3], 'utf8').replaceAll('projects/wavely-cf217/', `projects/${PROJECT}/`));
let failed = 0;
for (const s of steps) {
  const res = await fetch(`http://127.0.0.1:8089/v1/projects/${PROJECT}/databases/(default)/documents:commit`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token(s.uid)}` },
    body: JSON.stringify({ writes: s.writes }),
  });
  const ok = res.ok;
  const body = ok ? '' : `${res.status} ${(await res.json()).error?.status ?? ''}`;
  if (ok === s.ok) {
    console.log('ok   ', `${s.uid}: ${s.name}`, ok ? '' : `(abgelehnt: ${body})`);
  } else {
    failed++;
    console.log('FAIL ', `${s.uid}: ${s.name}`, ok ? '(sollte abgelehnt werden)' : `- ${body}`);
  }
}
// Stand am Ende
const final = await fetch(`http://127.0.0.1:8089/v1/projects/${PROJECT}/databases/(default)/documents/sharedPlaylists/rest1`, { headers: { Authorization: 'Bearer owner' } }).then((r) => r.json());
const f = final.fields ?? {};
const list = (v) => (v?.arrayValue?.values ?? []).map((x) => x.stringValue).join(',');
console.log(`\nEnde: name=${f.name?.stringValue} members=[${list(f.members)}] invited=[${list(f.invited)}] mode=${f.mode?.stringValue} rev=${f.rev?.integerValue}`);
console.log(`${steps.length - failed} ok, ${failed} fehlgeschlagen`);
await env.cleanup();
process.exit(failed ? 1 : 0);
