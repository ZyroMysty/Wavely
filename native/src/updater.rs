//! Updates: `latest.json` am neuesten GitHub-Release (dieselbe Datei, die auch die alte
//! Tauri-Wavely abfragt) verweist auf den Installer. Der Installer ist mit dem Wavely-Schlüssel signiert
//! (gleiches Verfahren wie Tauri: minisign); ohne gültige Signatur wird nichts installiert.

use std::sync::Arc;

use base64::{engine::general_purpose::STANDARD, Engine};
use serde::Deserialize;

use crate::App;

const MANIFEST: &str = "https://github.com/ZyroMysty/Wavely/releases/latest/download/latest.json";
/// Test-Kanal (nur Admins mit „Testversionen erhalten“): bekommt jede Version, auch Testversionen
const TEST_MANIFEST: &str = "https://raw.githubusercontent.com/ZyroMysty/Wavely/main/updates/latest-test.json";
/// Alle Releases (für „Version auswählen“)
const RELEASES: &str = "https://api.github.com/repos/ZyroMysty/Wavely/releases?per_page=50";
/// Älteste Version der nativen App – davor kam die Tauri-Wavely, die nicht mehr angeboten wird
const FIRST_NATIVE: &str = "0.17.0-native.1";
/// Öffentlicher Schlüssel (derselbe wie bei der alten Tauri-Wavely)
const PUBKEY: &str = "dW50cnVzdGVkIGNvbW1lbnQ6IG1pbmlzaWduIHB1YmxpYyBrZXk6IEUxQUQyQzQyMDk2QkQzRTYKUldUbTAyc0pRaXl0NGZSTGo5YWpKbnJCMTBZNFc3UFhaSFRqdkJsNS9Xd2hhNVFCdGVZRjRSUzkK";

#[derive(Clone)]
pub struct Manifest {
    pub version: String,
    pub notes: Option<String>,
    pub url: String,
    /// Inhalt der .sig-Datei (Base64)
    pub signature: String,
}

/// latest.json im Tauri-Format: { version, notes, platforms: { "windows-x86_64": { url, signature } } }
#[derive(Deserialize)]
struct LatestJson {
    version: String,
    notes: Option<String>,
    platforms: std::collections::HashMap<String, Platform>,
}

#[derive(Deserialize)]
struct Platform {
    url: String,
    signature: String,
}

impl LatestJson {
    fn into_manifest(mut self) -> Result<Manifest, String> {
        let platform = self.platforms.remove("windows-x86_64").ok_or("Kein Update für Windows")?;
        Ok(Manifest { version: self.version, notes: self.notes, url: platform.url, signature: platform.signature })
    }
}

fn newer(remote: &str, current: &str) -> bool {
    match (semver::Version::parse(remote), semver::Version::parse(current)) {
        (Ok(r), Ok(c)) => r > c,
        _ => false,
    }
}

/// Als Update anbieten? Wer eine Testversion hat und keine Testversionen mehr will, bekommt die
/// stabile Version, auch wenn deren Nummer kleiner ist (wie in der alten Wavely).
fn offer(remote: &str, current: &str, test: bool) -> bool {
    let downgrade = !test && current.contains('-') && remote != current;
    newer(remote, current) || downgrade
}

async fn fetch_latest(url: &str) -> Result<Manifest, String> {
    let response = reqwest::get(url).await.map_err(|_| "Keine Verbindung".to_string())?;
    if !response.status().is_success() {
        return Err(format!("Update-Server antwortete mit {}", response.status()));
    }
    response.json::<LatestJson>().await.map_err(|e| e.to_string())?.into_manifest()
}

/// Eintrag der GitHub-Release-Liste
#[derive(Deserialize)]
struct GhRelease {
    tag_name: String,
    prerelease: bool,
    body: Option<String>,
    assets: Vec<GhAsset>,
}

#[derive(Deserialize)]
struct GhAsset {
    name: String,
    browser_download_url: String,
}

/// Version, die ein Admin gezielt installieren kann
#[derive(Clone)]
pub struct Choice {
    pub version: String,
    pub test: bool,
    notes: Option<String>,
    installer: String,
    /// .sig-Datei am Release, sonst latest.json am Release (enthält die Signatur)
    signature_url: String,
    signature_in_json: bool,
}

fn http() -> reqwest::Client {
    reqwest::Client::builder().user_agent("Wavely").build().unwrap_or_default()
}

/// Native Versionen mit Installer und Signatur, neueste zuerst
async fn list_versions() -> Result<Vec<Choice>, String> {
    let response = http().get(RELEASES).send().await.map_err(|_| "Keine Verbindung".to_string())?;
    if !response.status().is_success() {
        return Err(format!("GitHub antwortete mit {}", response.status()));
    }
    let releases: Vec<GhRelease> = response.json().await.map_err(|e| e.to_string())?;
    let first = semver::Version::parse(FIRST_NATIVE).map_err(|e| e.to_string())?;
    let mut list: Vec<(semver::Version, Choice)> = releases
        .into_iter()
        .filter_map(|r| {
            let version = r.tag_name.trim_start_matches('v').to_string();
            let parsed = semver::Version::parse(&version).ok().filter(|v| *v >= first)?;
            let installer = r.assets.iter().find(|a| a.name.ends_with("_x64-setup.exe"))?;
            let sig = r.assets.iter().find(|a| a.name == format!("{}.sig", installer.name));
            let json = r.assets.iter().find(|a| a.name == "latest.json");
            let (signature_url, signature_in_json) = match (sig, json) {
                (Some(sig), _) => (sig.browser_download_url.clone(), false),
                (None, Some(json)) => (json.browser_download_url.clone(), true),
                _ => return None,
            };
            Some((
                parsed,
                Choice {
                    version,
                    test: r.prerelease,
                    notes: r.body,
                    installer: installer.browser_download_url.clone(),
                    signature_url,
                    signature_in_json,
                },
            ))
        })
        .collect();
    list.sort_by(|a, b| b.0.cmp(&a.0));
    Ok(list.into_iter().map(|(_, c)| c).collect())
}

impl Choice {
    async fn manifest(&self) -> Result<Manifest, String> {
        let signature = if self.signature_in_json {
            fetch_latest(&self.signature_url).await?.signature
        } else {
            let response = http().get(&self.signature_url).send().await.map_err(|e| e.to_string())?;
            response.text().await.map_err(|e| e.to_string())?.trim().to_string()
        };
        Ok(Manifest { version: self.version.clone(), notes: self.notes.clone(), url: self.installer.clone(), signature })
    }
}

fn verify(data: &[u8], signature_b64: &str) -> Result<(), String> {
    let key_text = String::from_utf8(STANDARD.decode(PUBKEY).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
    let key_line = key_text.lines().nth(1).ok_or("Schlüssel ungültig")?;
    let key = minisign_verify::PublicKey::from_base64(key_line).map_err(|e| e.to_string())?;
    let sig_text = String::from_utf8(STANDARD.decode(signature_b64.trim()).map_err(|e| e.to_string())?).map_err(|e| e.to_string())?;
    let signature = minisign_verify::Signature::decode(&sig_text).map_err(|e| e.to_string())?;
    key.verify(data, &signature, false).map_err(|_| "Die Signatur des Updates stimmt nicht – Installation abgebrochen.".to_string())
}

impl App {
    /// Nach Updates suchen; `manual`: auch melden, wenn es keins gibt
    pub fn check_update(self: &Arc<Self>, manual: bool) {
        let app = self.clone();
        self.rt.spawn(async move {
            let test = app.test_channel();
            let current = env!("CARGO_PKG_VERSION");
            let stable = fetch_latest(MANIFEST).await;
            // Test-Kanal: Fehler zählen nicht, dann gilt der stabile
            let testing = if test { fetch_latest(TEST_MANIFEST).await.ok() } else { None };
            let result = match (stable, testing) {
                (Ok(s), Some(t)) => Ok(if newer(&t.version, &s.version) { t } else { s }),
                (Err(_), Some(t)) => Ok(t),
                (s, None) => s,
            };
            match result {
                Ok(m) if offer(&m.version, current, test) => {
                    // Hinweis-Fenster nur einmal pro Version (oder wenn selbst gesucht)
                    let known = app.update.lock().unwrap().replace(m.clone()).is_some_and(|old| old.version == m.version);
                    if manual || !known {
                        let notes = m.notes.clone().unwrap_or_default();
                        // Markdown-Spiegelstriche als Aufzählungspunkte
                        let notes = notes.lines().map(|l| l.strip_prefix("- ").map(|r| format!("•  {r}")).unwrap_or(l.to_string())).collect::<Vec<_>>().join("\n");
                        let version = m.version.clone();
                        app.ui(move |ui| {
                            let n = slint::ComponentHandle::global::<crate::UpdateNotice>(ui);
                            n.set_version(version.into());
                            n.set_notes(notes.into());
                            n.set_open(true);
                        });
                    }
                    app.settings_changed();
                }
                Ok(_) if manual => app.toast("Wavely ist aktuell", false),
                Err(e) if manual => {
                    let a = app.clone();
                    app.toast_problem_retry("update", "Die Suche nach Updates hat nicht geklappt", &e, Some(move || a.check_update(true)));
                }
                _ => {}
            }
        });
    }

    /// Gefundenes Update laden, prüfen und still installieren (Wavely startet danach neu)
    pub fn install_update(self: &Arc<Self>) {
        let Some(manifest) = self.update.lock().unwrap().clone() else { return };
        self.install_manifest(manifest);
    }

    /// Admins: „Testversionen erhalten“ ist an
    pub fn test_channel(&self) -> bool {
        self.account.admin.load(std::sync::atomic::Ordering::Relaxed) && self.settings.lock().unwrap().test_channel
    }

    /// Admins: Liste der Versionen als Menü zeigen
    pub fn open_version_menu(self: &Arc<Self>) {
        if !self.account.admin.load(std::sync::atomic::Ordering::Relaxed) {
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            match list_versions().await {
                Ok(list) if !list.is_empty() => {
                    let current = env!("CARGO_PKG_VERSION");
                    let entries: Vec<(String, String, &'static str)> = list
                        .iter()
                        .map(|c| {
                            let mut label = format!("Wavely {}", c.version);
                            if c.test {
                                label.push_str(" (Testversion)");
                            }
                            if c.version == current {
                                label.push_str(" – installiert");
                            }
                            let icon = if c.version == current { crate::icon::CHECK } else { crate::icon::DOWNLOAD };
                            (format!("version:{}", c.version), label, icon)
                        })
                        .collect();
                    *app.versions.lock().unwrap() = list;
                    let _ = slint::invoke_from_event_loop(move || {
                        let (x, y) = app
                            .ui
                            .upgrade()
                            .map(|ui| {
                                use slint::ComponentHandle;
                                let size = ui.window().size().to_logical(ui.window().scale_factor());
                                ((size.width - 380.0).max(0.0), 120.0)
                            })
                            .unwrap_or((400.0, 120.0));
                        app.simple_menu(entries, x, y);
                    });
                }
                Ok(_) => app.toast("Keine Versionen gefunden", true),
                Err(e) => {
                    let a = app.clone();
                    app.toast_problem_retry("update", "Die Versionen konnten nicht geladen werden", &e, Some(move || a.open_version_menu()));
                }
            }
        });
    }

    /// Admins: gewählte Version installieren (auch ältere; Signatur wird geprüft)
    pub fn install_version(self: &Arc<Self>, version: &str) {
        let Some(choice) = self.versions.lock().unwrap().iter().find(|c| c.version == version).cloned() else { return };
        if version == env!("CARGO_PKG_VERSION") {
            self.toast(&format!("Wavely {version} ist schon installiert"), false);
            return;
        }
        let app = self.clone();
        self.rt.spawn(async move {
            match choice.manifest().await {
                Ok(manifest) => app.install_manifest(manifest),
                Err(e) => {
                    let a = app.clone();
                    let version = choice.version.clone();
                    app.toast_problem_retry("update", &format!("Version {} konnte nicht geladen werden", choice.version), &e, Some(move || a.install_version(&version)));
                }
            }
        });
    }

    fn install_manifest(self: &Arc<Self>, manifest: Manifest) {
        self.toast(&format!("Wavely {} wird geladen…", manifest.version), false);
        let app = self.clone();
        self.rt.spawn(async move {
            let result: Result<std::path::PathBuf, String> = async {
                let bytes = reqwest::get(&manifest.url).await.map_err(|e| e.to_string())?.bytes().await.map_err(|e| e.to_string())?;
                verify(&bytes, &manifest.signature)?;
                let path = std::env::temp_dir().join(format!("wavely-{}-setup.exe", manifest.version));
                std::fs::write(&path, &bytes).map_err(|e| e.to_string())?;
                Ok(path)
            }
            .await;
            match result {
                Ok(path) => {
                    // Erst speichern und beenden, dann installiert der Installer und startet neu
                    let _ = slint::invoke_from_event_loop(move || {
                        app.stats_flush();
                        app.save_resume();
                        app.save_settings();
                        if std::process::Command::new(&path).arg("/S").spawn().is_ok() {
                            let _ = slint::quit_event_loop();
                        }
                    });
                }
                Err(e) => {
                    let a = app.clone();
                    let manifest = manifest.clone();
                    app.toast_problem_retry("update", "Das Update konnte nicht geladen werden", &e, Some(move || a.install_manifest(manifest.clone())));
                }
            }
        });
    }
}

#[cfg(test)]
mod tests {
    /// Echte Release-Liste von GitHub (Netz nötig): cargo test -- --ignored versions_from_github
    #[test]
    #[ignore]
    fn versions_from_github() {
        let rt = tokio::runtime::Runtime::new().unwrap();
        let list = rt.block_on(super::list_versions()).unwrap();
        for c in &list {
            println!("{} test={} json={}", c.version, c.test, c.signature_in_json);
        }
        let first = list.first().expect("mindestens eine Version");
        let m = rt.block_on(first.manifest()).unwrap();
        assert!(!m.signature.is_empty());
    }

    /// latest.json im Format der GitHub-Releases (wie die alte Tauri-Wavely sie liest)
    #[test]
    fn reads_latest_json() {
        let json = r#"{"version":"1.0.1","notes":"- Neu","pub_date":"2026-12-01T00:00:00Z","platforms":{"windows-x86_64":{"signature":"c2ln","url":"https://example.com/setup.exe"}}}"#;
        let m = serde_json::from_str::<super::LatestJson>(json).unwrap().into_manifest().unwrap();
        assert_eq!((m.version.as_str(), m.url.as_str(), m.signature.as_str()), ("1.0.1", "https://example.com/setup.exe", "c2ln"));
    }

    /// Prüft den zuletzt gebauten Installer (falls vorhanden) gegen seine Signatur
    #[test]
    fn signature_of_built_installer() {
        let dist = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("dist");
        let setup = dist.join(format!("Wavely_{}_x64-setup.exe", env!("CARGO_PKG_VERSION")));
        let (Ok(data), Ok(sig)) = (std::fs::read(&setup), std::fs::read_to_string(setup.with_extension("exe.sig"))) else { return };
        super::verify(&data, &sig).expect("Signatur gültig");
        let mut broken = data.clone();
        broken[100] ^= 1;
        assert!(super::verify(&broken, &sig).is_err());
    }
}
