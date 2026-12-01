// Wavely auf GitHub veröffentlichen.
//
//   npm run build
//   npm run release
//
// Lädt den signierten Installer als GitHub-Release hoch, mit den Notizen der Version aus CHANGELOG.md.
// Update-Kanäle:
// - latest.json am Release (releases/latest/download/latest.json): fragen Wavely ab 1.0.1 und die
//   alte Tauri-Wavely ab. Nur bei vollen Versionen (ohne Zusatz, z. B. 1.0.1).
// - updates/latest-native.json im Branch „native“: fragt Wavely 1.0.0 ab. Nur bei vollen Versionen.
//   Der Branch „native“ wird dafür bei jedem Release auf main mitgezogen.
// - updates/latest-test.json auf main: Test-Kanal der alten Tauri-Wavely (Admins). Bekommt
//   jede Version, auch Testversionen (z. B. 1.1.0-test.1, als Pre-Release).
//
// --replace: Installer einer schon veröffentlichten Version austauschen (gleiche Versionsnummer)
// Das GitHub-Token kommt aus der Git-Anmeldung (Git Credential Manager), es wird nirgends gespeichert.
import { execFileSync } from "node:child_process";
import { readFileSync, existsSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";

const REPO = "ZyroMysty/Wavely";
const root = join(import.meta.dirname, "..");
const version = readFileSync(join(root, "native", "Cargo.toml"), "utf8").match(/^version\s*=\s*"([^"]+)"/m)[1];
const tag = `v${version}`;
const isTest = version.includes("-");

const changelog = readFileSync(join(root, "CHANGELOG.md"), "utf8").replace(/\r/g, "");
const section = changelog.split(/^## /m).find((part) => part.startsWith(`${version} `) || part.startsWith(`${version}\n`));
const notes = section?.split("\n").slice(1).join("\n").trim();
if (!notes) throw new Error(`In CHANGELOG.md fehlt der Abschnitt „## ${version}“.`);

const installer = join(root, "native", "dist", `Wavely_${version}_x64-setup.exe`);
for (const file of [installer, `${installer}.sig`]) {
  if (!existsSync(file)) throw new Error(`${file} fehlt – erst „npm run build“ ausführen.`);
}
const signature = readFileSync(`${installer}.sig`, "utf8").trim();

// Nur veröffentlichen, was auch auf GitHub liegt
const git = (...args) => execFileSync("git", args, { cwd: root, encoding: "utf8" }).trim();
const dirty = git("status", "--porcelain").split("\n").filter(Boolean);
if (dirty.length) throw new Error(`Es gibt nicht committete Änderungen:\n${dirty.join("\n")}`);
// Veröffentlicht wird immer der Stand von main
execFileSync("git", ["push", "origin", "HEAD:main", "HEAD:native"], { cwd: root, stdio: "inherit" });
const head = git("rev-parse", "HEAD");

const credentials = execFileSync("git", ["credential", "fill"], { input: "protocol=https\nhost=github.com\n\n", encoding: "utf8" });
const token = credentials.match(/^password=(.*)$/m)?.[1];
if (!token) throw new Error("Keine GitHub-Anmeldung gefunden.");

async function github(path, options = {}) {
  const response = await fetch(path.startsWith("http") ? path : `https://api.github.com/repos/${REPO}${path}`, {
    ...options,
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "X-GitHub-Api-Version": "2022-11-28",
      ...options.headers,
    },
  });
  if (!response.ok) throw new Error(`GitHub ${response.status}: ${await response.text()}`);
  return response.status === 204 ? null : response.json();
}

const replace = process.argv.includes("--replace");
const existing = await fetch(`https://api.github.com/repos/${REPO}/releases/tags/${tag}`, { headers: { Authorization: `Bearer ${token}` } });
if (existing.ok && !replace) throw new Error(`Release ${tag} gibt es schon – Version in native/Cargo.toml erhöhen (oder --replace).`);

const name = basename(installer);
let release;
if (existing.ok) {
  release = await existing.json();
  console.log(`Tausche den Installer von ${tag} aus…`);
  await github(`/releases/${release.id}`, { method: "PATCH", body: JSON.stringify({ body: notes }) });
  for (const asset of release.assets.filter((a) => a.name === name || a.name === `${name}.sig`)) {
    await github(`/releases/assets/${asset.id}`, { method: "DELETE" });
  }
} else {
  console.log(`Erstelle ${isTest ? "Testversion" : "Release"} ${tag}…`);
  release = await github("/releases", {
    method: "POST",
    body: JSON.stringify({
      tag_name: tag,
      target_commitish: head,
      name: isTest ? `Wavely ${version} (Testversion)` : `Wavely ${version}`,
      body: notes,
      prerelease: isTest,
      make_latest: isTest ? "false" : "true",
    }),
  });
}

const upload = (file) => release.upload_url.replace(/\{.*\}$/, `?name=${encodeURIComponent(file)}`);
await github(upload(name), { method: "POST", body: readFileSync(installer), headers: { "Content-Type": "application/octet-stream" } });
// Signatur daneben: damit können Admins in Wavely jede Version gezielt installieren („Version auswählen“)
await github(upload(`${name}.sig`), { method: "POST", body: signature, headers: { "Content-Type": "text/plain" } });
console.log(`  hochgeladen: ${name} (+ .sig)`);

const url = `https://github.com/${REPO}/releases/download/${tag}/${name}`;
const latest = { version, notes, pub_date: new Date().toISOString(), platforms: { "windows-x86_64": { signature, url } } };

if (!isTest) {
  // latest.json am Release
  for (const asset of (release.assets ?? []).filter((a) => a.name === "latest.json")) {
    await github(`/releases/assets/${asset.id}`, { method: "DELETE" });
  }
  await github(upload("latest.json"), { method: "POST", body: JSON.stringify(latest, null, 2), headers: { "Content-Type": "application/json" } });
  console.log("  latest.json hochgeladen");

  // Für Wavely 1.0.0 (fragt im Branch „native“ nach, der deshalb immer auf main mitgezogen wird)
  writeFileSync(join(root, "updates", "latest-native.json"), JSON.stringify({ version, notes, url, signature }, null, 2) + "\n");
  console.log("  updates/latest-native.json aktualisiert");
}

// Test-Kanal der alten Tauri-Wavely
writeFileSync(join(root, "updates", "latest-test.json"), JSON.stringify(latest, null, 2) + "\n");
console.log("  updates/latest-test.json aktualisiert");

execFileSync("git", ["add", "updates"], { cwd: root });
if (git("status", "--porcelain", "updates")) {
  execFileSync("git", ["commit", "-q", "-m", `Update-Kanäle: Wavely ${version}`], { cwd: root });
}
execFileSync("git", ["push", "-q", "origin", "HEAD:main", "HEAD:native"], { cwd: root, stdio: "inherit" });
console.log(`Fertig: ${release.html_url}`);
