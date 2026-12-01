// Baut Wavely: Release-Build, Installer (NSIS) und Signatur für automatische Updates.
// Aufruf: npm run build
// Ergebnis in native/dist/: Wavely_<Version>_x64-setup.exe und Wavely_<Version>_x64-setup.exe.sig

import { execFileSync } from "node:child_process";
import { copyFileSync, existsSync, mkdirSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

const root = join(import.meta.dirname, "..");
const native = join(root, "native");
const version = readFileSync(join(native, "Cargo.toml"), "utf8").match(/^version = "([^"]+)"/m)[1];
const dist = join(native, "dist");
const stage = join(dist, "stage");
mkdirSync(stage, { recursive: true });

console.log(`Baue Wavely ${version} …`);
execFileSync("cargo", ["build", "--release"], { cwd: native, stdio: "inherit" });
copyFileSync(join(native, "target", "release", "wavely-native.exe"), join(stage, "wavely-native.exe"));

// yt-dlp mitliefern (npm run setup:ytdlp lädt es nach native/bin)
const ytdlp = [join(native, "bin", "yt-dlp.exe"), join(process.env.APPDATA, "com.wavely.native", "bin", "yt-dlp.exe")].find(existsSync);
if (!ytdlp) throw new Error("yt-dlp.exe nicht gefunden (npm run setup:ytdlp)");
copyFileSync(ytdlp, join(stage, "yt-dlp.exe"));

const setup = join(dist, `Wavely_${version}_x64-setup.exe`);
const makensis = join(process.env.LOCALAPPDATA, "tauri", "NSIS", "makensis.exe");
if (!existsSync(makensis)) throw new Error(`NSIS nicht gefunden: ${makensis}`);
execFileSync(makensis, [`/DVERSION=${version}`, `/DSOURCE=${stage}`, `/DOUTFILE=${setup}`, join(native, "installer", "wavely.nsi")], {
  stdio: "inherit",
});

// Signieren mit dem Wavely-Schlüssel (ohne Passwort). Die Tauri-CLI dient nur noch zum Signieren
// (minisign, gleiches Format wie bisher – sonst würde die alte Wavely das Update ablehnen).
const key = join(homedir(), ".tauri", "wavely.key");
const tauri = [join(root, "node_modules", ".bin", "tauri.cmd"), join(root, "..", "wavely", "node_modules", ".bin", "tauri.cmd")].find(existsSync);
if (!tauri) throw new Error("Tauri-CLI zum Signieren nicht gefunden (npm install)");
execFileSync(tauri, ["signer", "sign", `"${setup}"`], {
  stdio: "inherit",
  shell: true,
  env: { ...process.env, TAURI_SIGNING_PRIVATE_KEY: readFileSync(key, "utf8").trim(), TAURI_SIGNING_PRIVATE_KEY_PASSWORD: "" },
});
console.log(`Fertig: ${setup}`);
