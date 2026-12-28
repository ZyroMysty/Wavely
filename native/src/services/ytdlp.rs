//! yt-dlp als Hilfsprogramm: liefert die Audio-Stream-Adressen für YouTube Music.
//! Es liegt als Kopie im App-Datenordner, damit es sich selbst aktualisieren kann.

use std::{
    path::PathBuf,
    process::Stdio,
    time::{Duration, SystemTime},
};

use serde::Deserialize;
use tokio::process::Command;

/// Wie oft yt-dlp nach Updates sucht
const UPDATE_INTERVAL: Duration = Duration::from_secs(24 * 60 * 60);
/// Unter Windows kein Konsolenfenster öffnen
const CREATE_NO_WINDOW: u32 = 0x0800_0000;
/// Deno (JavaScript-Umgebung): yt-dlp braucht sie für Ab-18-Songs, die nur mit Anmeldung kommen –
/// YouTube verlangt dann ein JavaScript-Rätsel. Wird erst beim ersten solchen Song geladen.
const DENO_ZIP: &str = "https://github.com/denoland/deno/releases/latest/download/deno-x86_64-pc-windows-msvc.zip";
/// YouTube-Clients für Stream-Adressen: Wavely lädt die Datei selbst, und die Adressen des
/// TV-Clients (seit yt-dlp 2026.11 bevorzugt) gehen nur innerhalb von yt-dlp – sonst 403.
/// „visionos“ und „android_vr“ liefern direkt ladbare Adressen. Nur diese beiden fragen: Steht
/// „default“ mit in der Liste, nimmt die Formatwahl („webm“ bevorzugt) die webm-Datei des
/// TV-Clients, sobald visionos für einen Song nur m4a hat – und die gibt 403 (Ticket #129).
/// Segment-Listen (HLS/DASH) braucht Wavely nicht; ohne sie antwortet yt-dlp deutlich schneller.
const STREAM_CLIENTS: &str = "youtube:player_client=visionos,android_vr;skip=hls,dash,translated_subs";
/// Rückfall, wenn die beiden nichts liefern, und mit Anmeldung (beide können keine Cookies)
const STREAM_CLIENTS_DEFAULT: &str = "youtube:player_client=default";
/// Ab-18-Song ohne Anmeldung: nur ein Hinweis, kein Fehler (wird nicht gemeldet)
const LOGIN_NEEDED: &str = "Ab 18 – dafür bei YouTube Music anmelden (Einstellungen → YouTube Music)";
/// YouTube nimmt die übergebene Anmeldung nicht an (abgelaufen oder inzwischen erneuert): yt-dlp
/// fragt dann ohne Anmeldung und meldet wieder „Sign in to confirm your age“ (Ticket #128)
const LOGIN_REJECTED: &str = "Anmeldung abgelaufen – YouTube hat die Anmeldung für den Ab-18-Song nicht angenommen";
/// Anmeldung ist gültig, aber im Google-Konto fehlt der Altersnachweis (in der EU Pflicht)
const AGE_UNVERIFIED: &str = "Altersnachweis fehlt – YouTube verlangt ihn für Ab-18-Songs im Google-Konto";
/// Länger wird nicht auf die Freischaltung einer Stream-Adresse gewartet
const MAX_STREAM_WAIT: Duration = Duration::from_secs(15);
/// So lange wird die Anmeldung nach einem vergeblichen Auffrischen nicht noch einmal aufgefrischt
const REFRESH_RETRY: Duration = Duration::from_secs(10 * 60);

/// Frischt die YouTube-Anmeldung auf (unsichtbarer Browser) und meldet, ob es geklappt hat
pub type RefreshLogin = Box<dyn Fn() -> tokio::sync::oneshot::Receiver<bool> + Send + Sync>;

/// Womit yt-dlp aufgerufen wird
#[derive(Clone, Copy, PartialEq)]
enum Login<'a> {
    None,
    /// 256 kbit mit YouTube Premium
    Premium,
    /// Ab-18-Song: Anmeldung + Deno (JavaScript-Umgebung)
    Age(&'a std::path::Path),
}

/// Eigene Kopie der Cookie-Datei für einen Aufruf: yt-dlp schreibt die Datei am Ende zurück. Nimmt
/// YouTube die Anmeldung nicht an, stünde sie danach nicht mehr drin – auch für alle weiteren Songs.
struct CookieCopy(PathBuf);

impl CookieCopy {
    fn new(original: &std::path::Path) -> Result<Self, String> {
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let n = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let path = original.with_file_name(format!("cookies-{}-{n}.tmp", std::process::id()));
        std::fs::copy(original, &path).map_err(err)?;
        Ok(Self(path))
    }
}

impl Drop for CookieCopy {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

/// Gewünschte Audioqualität (Einstellungen → Wiedergabe / Offline)
#[derive(Clone, Copy, PartialEq, Default, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Quality {
    /// ~64 kbit Opus – etwa halber Speicher, klingt dank Opus trotzdem ordentlich
    Low,
    /// Beste Qualität ohne Premium (Opus/AAC ~130 kbit)
    #[default]
    High,
    /// 256 kbit AAC – nur mit YouTube Premium (Anmelde-Cookies werden an yt-dlp übergeben)
    Premium,
}

impl Quality {
    fn format(self, youtube: bool) -> &'static str {
        match (self, youtube) {
            (Quality::Low, _) => "bestaudio[abr<=80]/bestaudio",
            (Quality::Premium, true) => "bestaudio[abr>200]/bestaudio[ext=webm]/bestaudio",
            (_, true) => "bestaudio[ext=webm]/bestaudio",
            (_, false) => "bestaudio/best",
        }
    }
}

#[derive(Default)]
struct QualitySettings {
    stream: Quality,
    download: Quality,
    /// Cookie-Datei mit der YouTube-Anmeldung (für „Premium“ und Ab-18-Songs)
    cookies: Option<PathBuf>,
}

/// So lange wird „Premium“ nach einem Fehlschlag übersprungen (spart den doppelten yt-dlp-Aufruf)
const PREMIUM_RETRY: Duration = Duration::from_secs(30 * 60);

#[derive(Clone)]
pub struct YtDlp {
    path: PathBuf,
    quality: std::sync::Arc<std::sync::Mutex<QualitySettings>>,
    /// Zeitpunkt, an dem „Premium“ zuletzt fehlgeschlagen ist
    premium_failed: std::sync::Arc<std::sync::Mutex<Option<std::time::Instant>>>,
    /// Deno nur einmal gleichzeitig laden
    deno_lock: std::sync::Arc<tokio::sync::Mutex<()>>,
    /// Anmeldung auffrischen (setzt die App nach dem Start)
    refresh_login: std::sync::Arc<std::sync::Mutex<Option<RefreshLogin>>>,
    /// Zeitpunkt, an dem das Auffrischen zuletzt nichts gebracht hat
    refresh_failed: std::sync::Arc<std::sync::Mutex<Option<std::time::Instant>>>,
}

pub struct AudioInfo {
    pub url: String,
    pub size: u64,
    pub mime: String,
    pub headers: Vec<(String, String)>,
}

#[derive(Deserialize)]
struct Format {
    url: String,
    ext: Option<String>,
    filesize: Option<u64>,
    filesize_approx: Option<u64>,
    /// „https“ für direkte Dateien; „m3u8_native“ & Co. kann der Player nicht stückweise laden
    protocol: Option<String>,
    /// Unix-Zeit, ab der YouTube die Adresse freigibt (TV-Client: ein paar Sekunden später, vorher 403)
    available_at: Option<f64>,
    #[serde(default)]
    http_headers: std::collections::HashMap<String, String>,
}

fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}

impl YtDlp {
    /// Kopiert das mitgelieferte yt-dlp beim ersten Start in den App-Datenordner.
    pub fn init(paths: &crate::host::Paths) -> Result<Self, String> {
        let dir = paths.data.join("bin");
        std::fs::create_dir_all(&dir).map_err(err)?;
        let path = dir.join("yt-dlp.exe");

        if !path.exists() {
            let bundled = std::env::current_exe()
                .map_err(err)?
                .parent()
                .ok_or("App-Ordner nicht gefunden")?
                .join("yt-dlp.exe");
            std::fs::copy(&bundled, &path)
                .map_err(|e| format!("yt-dlp nicht gefunden ({}): {e}", bundled.display()))?;
        }
        Ok(Self { path, quality: Default::default(), premium_failed: Default::default(), deno_lock: Default::default(), refresh_login: Default::default(), refresh_failed: Default::default() })
    }

    pub fn set_quality(&self, stream: Quality, download: Quality, cookies: Option<PathBuf>) {
        *self.quality.lock().unwrap() = QualitySettings { stream, download, cookies };
        // Neue Einstellung oder neue Anmeldung: Premium wieder versuchen
        *self.premium_failed.lock().unwrap() = None;
    }

    /// Ob dieser Aufruf „Premium“ (mit Anmelde-Cookies) versuchen soll
    fn wants_premium(&self, download: bool, youtube: bool) -> bool {
        let settings = self.quality.lock().unwrap();
        let quality = if download { settings.download } else { settings.stream };
        let recently_failed = self.premium_failed.lock().unwrap().is_some_and(|t| t.elapsed() < PREMIUM_RETRY);
        quality == Quality::Premium && youtube && settings.cookies.is_some() && !recently_failed
    }

    /// Premium hat nicht geklappt: eine Weile ohne Anmeldung („Hoch“) weitermachen
    pub fn mark_premium_failed(&self) {
        *self.premium_failed.lock().unwrap() = Some(std::time::Instant::now());
    }

    /// Wird beim Start gesetzt: So frischt die App die Anmeldung auf
    pub fn on_refresh_login(&self, refresh: RefreshLogin) {
        *self.refresh_login.lock().unwrap() = Some(refresh);
    }

    /// Formatauswahl und Anmeldung für einen Aufruf. Ohne `Login::Premium` wird „Premium“ zu „Hoch“ –
    /// das klappt auch, wenn YouTube die angemeldete Abfrage verweigert.
    /// Die Cookie-Kopie muss bis zum Ende des Aufrufs leben.
    fn login_args(&self, download: bool, youtube: bool, login: Login) -> Result<(Vec<String>, Option<CookieCopy>), String> {
        let (mut quality, cookies) = {
            let settings = self.quality.lock().unwrap();
            (if download { settings.download } else { settings.stream }, settings.cookies.clone())
        };
        if quality == Quality::Premium && login != Login::Premium {
            quality = Quality::High;
        }
        let mut args = vec!["-f".to_string(), quality.format(youtube).to_string()];
        let copy = match (login, cookies) {
            (Login::None, _) | (_, None) => None,
            (_, Some(cookies)) => Some(CookieCopy::new(&cookies)?),
        };
        if let Some(copy) = &copy {
            args.push("--cookies".into());
            args.push(copy.0.to_string_lossy().into_owned());
        }
        if let Login::Age(deno) = login {
            // Ausführliche Ausgabe: Nur dort steht, warum YouTube den Song nicht freigibt (login_problem)
            args.extend(["--js-runtimes".into(), format!("deno:{}", deno.display()), "-v".into()]);
        } else {
            args.push("--no-warnings".into());
        }
        Ok((args, copy))
    }

    fn command(&self) -> Command {
        let mut cmd = Command::new(&self.path);
        cmd.stdin(Stdio::null()).kill_on_drop(true);
        #[cfg(windows)]
        cmd.creation_flags(CREATE_NO_WINDOW);
        cmd
    }

    /// Sucht höchstens einmal am Tag nach einer neuen yt-dlp-Version.
    pub async fn update_if_due(&self) {
        let marker = self.path.with_extension("checked");
        let due = std::fs::metadata(&marker)
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| SystemTime::now().duration_since(t).ok())
            .is_none_or(|age| age > UPDATE_INTERVAL);
        if !due {
            return;
        }
        let ok = self
            .command()
            .arg("-U")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .await
            .is_ok_and(|s| s.success());
        if ok {
            let _ = std::fs::write(&marker, b"");
        }
    }

    /// Lädt ein YouTube-Video als Audiodatei nach `dir/<video_id>.<ext>` und gibt den Pfad zurück.
    pub async fn download(&self, video_id: &str, dir: &std::path::Path) -> Result<PathBuf, String> {
        let url = format!("https://music.youtube.com/watch?v={video_id}");
        self.download_url(&url, video_id, dir).await
    }

    /// Lädt eine beliebige von yt-dlp unterstützte Adresse (z. B. SoundCloud) nach `dir/<name>.<ext>`.
    pub async fn download_url(&self, url: &str, name: &str, dir: &std::path::Path) -> Result<PathBuf, String> {
        let youtube = url.contains("youtube.com");
        if self.wants_premium(true, youtube) {
            match self.try_download(url, name, dir, Login::Premium).await {
                Ok(path) => return Ok(path),
                Err(_) => self.mark_premium_failed(),
            }
        }
        match self.try_download(url, name, dir, Login::None).await {
            Err(e) if youtube && age_restricted(&e) => {
                let deno = self.age_ready().await?;
                match self.try_download(url, name, dir, Login::Age(&deno)).await {
                    Err(e) if e == LOGIN_REJECTED && self.refresh_login().await => {
                        self.after_refresh(self.try_download(url, name, dir, Login::Age(&deno)).await)
                    }
                    result => result,
                }
            }
            result => result,
        }
    }

    async fn try_download(&self, url: &str, name: &str, dir: &std::path::Path, login: Login<'_>) -> Result<PathBuf, String> {
        let template = dir.join(format!("{name}.%(ext)s"));
        let (args, _cookies) = self.login_args(true, url.contains("youtube.com"), login)?;
        let output = self
            .command()
            .args(args)
            .args([
                "--no-playlist",
                "--no-progress",
                "-q",
                "--print",
                "after_move:filepath",
                "-o",
            ])
            .arg(&template)
            .arg(url)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .output()
            .await
            .map_err(err)?;

        let stdout = String::from_utf8_lossy(&output.stdout);
        let path = stdout.lines().map(str::trim).rfind(|l| !l.is_empty()).map(PathBuf::from);
        match path {
            Some(path) if output.status.success() && path.exists() => Ok(path),
            _ => {
                Err(failure(&String::from_utf8_lossy(&output.stderr), login, "Download fehlgeschlagen"))
            }
        }
    }

    /// Stream-Adresse für ein YouTube-Video. Klappt „Premium“ nicht (YouTube verweigert die
    /// angemeldete Abfrage oder liefert nur Segment-Streams), geht es ohne Anmeldung weiter.
    pub async fn audio(&self, video_id: &str) -> Result<AudioInfo, String> {
        if self.wants_premium(false, true) {
            match self.try_audio(video_id, Login::Premium, STREAM_CLIENTS_DEFAULT).await {
                Ok(info) => return Ok(info),
                Err(_) => self.mark_premium_failed(),
            }
        }
        match self.try_audio(video_id, Login::None, STREAM_CLIENTS).await {
            Err(e) if age_restricted(&e) => {
                let deno = self.age_ready().await?;
                match self.try_audio(video_id, Login::Age(&deno), STREAM_CLIENTS_DEFAULT).await {
                    Err(e) if e == LOGIN_REJECTED && self.refresh_login().await => {
                        self.after_refresh(self.try_audio(video_id, Login::Age(&deno), STREAM_CLIENTS_DEFAULT).await)
                    }
                    result => result,
                }
            }
            // Gesperrt oder gelöscht: Andere Clients ändern daran nichts
            Err(e) if unavailable(&e) => Err(e),
            // Die beiden Clients liefern nichts Brauchbares: yt-dlp selbst wählen lassen
            Err(e) => self.try_audio(video_id, Login::None, STREAM_CLIENTS_DEFAULT).await.map_err(|_| e),
            result => result,
        }
    }

    /// Anmeldung bei YouTube gilt nicht mehr (abgelaufen): Cookie-Datei nicht mehr an yt-dlp geben
    pub fn forget_login(&self) {
        self.quality.lock().unwrap().cookies = None;
    }

    /// Ab-18-Songs brauchen Anmeldung und JavaScript-Umgebung: gibt den Pfad zu Deno zurück
    async fn age_ready(&self) -> Result<PathBuf, String> {
        if !self.quality.lock().unwrap().cookies.as_ref().is_some_and(|c| c.exists()) {
            return Err(LOGIN_NEEDED.into());
        }
        self.ensure_deno().await.map_err(|e| format!("Ab 18 – Hilfsprogramm konnte nicht geladen werden: {e}"))
    }

    /// YouTube hat die Anmeldung abgelehnt (meist inzwischen im Browser erneuert): auffrischen
    async fn refresh_login(&self) -> bool {
        if self.refresh_failed.lock().unwrap().is_some_and(|t| t.elapsed() < REFRESH_RETRY) {
            return false;
        }
        let done = self.refresh_login.lock().unwrap().as_ref().map(|refresh| refresh());
        let ok = match done {
            Some(done) => done.await.unwrap_or(false),
            None => false,
        };
        if !ok {
            *self.refresh_failed.lock().unwrap() = Some(std::time::Instant::now());
        }
        ok
    }

    /// Auch die frische Anmeldung abgelehnt: eine Weile nicht bei jedem Song neu auffrischen
    fn after_refresh<T>(&self, result: Result<T, String>) -> Result<T, String> {
        if result.as_ref().is_err_and(|e| e == LOGIN_REJECTED) {
            *self.refresh_failed.lock().unwrap() = Some(std::time::Instant::now());
        }
        result
    }

    /// Deno neben yt-dlp, beim ersten Bedarf von GitHub geladen (Prüfsumme wird kontrolliert)
    async fn ensure_deno(&self) -> Result<PathBuf, String> {
        let path = self.path.with_file_name("deno.exe");
        let _guard = self.deno_lock.lock().await;
        if path.exists() {
            return Ok(path);
        }
        let dir = self.path.with_file_name("deno-download");
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).map_err(err)?;
        let result = download_deno(&dir, &path).await;
        let _ = std::fs::remove_dir_all(&dir);
        result.map(|_| path)
    }

    async fn try_audio(&self, video_id: &str, login: Login<'_>, clients: &str) -> Result<AudioInfo, String> {
        let (args, _cookies) = self.login_args(false, true, login)?;
        let output = self
            .command()
            .args(args)
            .args(["--extractor-args", clients])
            .args([
                "-J",
                "--no-playlist",
                &format!("https://music.youtube.com/watch?v={video_id}"),
            ])
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .output()
            .await
            .map_err(err)?;

        if !output.status.success() {
            return Err(failure(&String::from_utf8_lossy(&output.stderr), login, "unbekannter Fehler"));
        }

        let format: Format = serde_json::from_slice(&output.stdout).map_err(err)?;
        if !format.protocol.as_deref().is_none_or(|p| p.starts_with("http")) {
            return Err("yt-dlp: nur Segment-Stream verfügbar".into());
        }
        if let Some(wait) = format.available_at.and_then(|at| stream_wait(at, SystemTime::now())) {
            tokio::time::sleep(wait).await;
        }
        let mime = match format.ext.as_deref() {
            Some("m4a") | Some("mp4") => "audio/mp4",
            _ => "audio/webm",
        };
        Ok(AudioInfo {
            url: format.url,
            size: format.filesize.or(format.filesize_approx).unwrap_or(0),
            mime: mime.into(),
            headers: format.http_headers.into_iter().collect(),
        })
    }
}

/// YouTube will eine Altersbestätigung
fn age_restricted(message: &str) -> bool {
    let m = message.to_lowercase();
    m.contains("confirm your age") || m.contains("age-restricted") || m.contains("inappropriate for some users")
}

/// Wie lange noch warten, bis YouTube die Adresse freigibt (eine Sekunde Reserve für ungenaue Uhren)
fn stream_wait(available_at: f64, now: SystemTime) -> Option<Duration> {
    let now = now.duration_since(SystemTime::UNIX_EPOCH).ok()?.as_secs_f64();
    let wait = available_at + 1.0 - now;
    (wait > 0.0).then(|| Duration::from_secs_f64(wait.min(MAX_STREAM_WAIT.as_secs_f64())))
}

/// Fehlermeldung aus der yt-dlp-Ausgabe
fn failure(stderr: &str, login: Login, fallback: &str) -> String {
    if matches!(login, Login::Age(_)) {
        if let Some(problem) = login_problem(stderr) {
            return problem.into();
        }
    }
    let lines = || stderr.lines().rev().filter(|l| !l.trim().is_empty());
    // Ausführliche Ausgabe: Nach der Fehlerzeile folgt noch, wo er im Programm passiert ist
    let message = lines().find(|l| l.starts_with("ERROR:")).or_else(|| lines().next()).unwrap_or(fallback);
    format!("yt-dlp: {message}")
}

/// Warum ein Ab-18-Song trotz Anmeldung nicht geht. YouTube meldet in beiden Fällen „Sign in to
/// confirm your age“ – erst die ausführliche Ausgabe von yt-dlp verrät den Unterschied:
/// Anmeldung ungültig (auffrischen hilft) oder Altersnachweis im Google-Konto fehlt.
fn login_problem(stderr: &str) -> Option<&'static str> {
    if stderr.contains("cookies are no longer valid") || !stderr.contains("Found YouTube account cookies") {
        Some(LOGIN_REJECTED)
    } else if stderr.contains("account age-verification") {
        Some(AGE_UNVERIFIED)
    } else {
        None
    }
}

/// Song gibt es nicht (mehr) oder er ist gesperrt
fn unavailable(message: &str) -> bool {
    let m = message.to_lowercase();
    ["video unavailable", "private video", "has been removed", "not available in your country", "blocked it in", "not made this video available"]
        .iter()
        .any(|w| m.contains(w))
}

async fn download_deno(dir: &std::path::Path, target: &std::path::Path) -> Result<(), String> {
    use sha2::Digest;
    let http = reqwest::Client::builder().user_agent("Wavely").build().map_err(err)?;
    let get = |url: String| {
        let http = http.clone();
        async move {
            let response = http.get(&url).send().await.map_err(err)?;
            if !response.status().is_success() {
                return Err(format!("GitHub antwortete mit {}", response.status()));
            }
            response.bytes().await.map_err(err)
        }
    };
    let (zip, sum) = tokio::try_join!(get(DENO_ZIP.to_string()), get(format!("{DENO_ZIP}.sha256sum")))?;
    // Prüfsummen-Datei: erste 64-stellige Hex-Zahl darin
    let sum = String::from_utf8_lossy(&sum);
    let expected = sum
        .split(|c: char| !c.is_ascii_hexdigit())
        .find(|w| w.len() == 64)
        .ok_or("Prüfsumme fehlt")?
        .to_lowercase();
    let actual: String = sha2::Sha256::digest(&zip).iter().map(|b| format!("{b:02x}")).collect();
    if actual != expected {
        return Err("Prüfsumme stimmt nicht".into());
    }
    let archive = dir.join("deno.zip");
    std::fs::write(&archive, &zip).map_err(err)?;
    // Windows bringt tar mit, das auch ZIP entpackt
    let mut tar = Command::new("tar");
    tar.arg("-xf").arg(&archive).arg("-C").arg(dir).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    #[cfg(windows)]
    tar.creation_flags(CREATE_NO_WINDOW);
    let ok = tar.status().await.is_ok_and(|s| s.success());
    let exe = dir.join("deno.exe");
    if !ok || !exe.exists() {
        return Err("Entpacken fehlgeschlagen".into());
    }
    std::fs::rename(&exe, target).map_err(err)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_age_restriction() {
        assert!(age_restricted("yt-dlp: ERROR: [youtube] 0NSFaermimM: Sign in to confirm your age. This video may be inappropriate for some users."));
        assert!(!age_restricted("yt-dlp: ERROR: [youtube] x: Video unavailable"));
    }

    /// Meldungen für die Oberfläche: verständlich, kein yt-dlp-Text, richtige Ursache
    #[test]
    fn age_messages() {
        use crate::problem::{classify, readable, Cause};
        assert_eq!(classify(LOGIN_NEEDED), Cause::AgeRestricted);
        assert_eq!(classify(LOGIN_REJECTED), Cause::LoginExpired);
        assert!(readable(LOGIN_NEEDED) && readable(LOGIN_REJECTED));
        assert_eq!(classify(AGE_UNVERIFIED), Cause::AgeUnverified);
        assert!(readable(AGE_UNVERIFIED));
        assert!(unavailable("yt-dlp: ERROR: [youtube] x: Video unavailable. This content isn't available."));
        assert!(!unavailable("yt-dlp: ERROR: [youtube] x: Requested format is not available"));
    }

    /// Abgelehnte Anmeldung und fehlender Altersnachweis haben dieselbe Fehlerzeile
    #[test]
    fn age_login_problem() {
        let error = "ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users.\n  File \"a.py\", line 1, in extract\n";
        let found = "[debug] [youtube] Found YouTube account cookies\n";
        let deno = std::path::Path::new("deno.exe");
        let age = |text: String| failure(&text, Login::Age(deno), "");
        assert_eq!(age(format!("{found}WARNING: [youtube] The provided YouTube account cookies are no longer valid. They\n{error}")), LOGIN_REJECTED);
        assert_eq!(age(error.to_string()), LOGIN_REJECTED);
        assert_eq!(
            age(format!("{found}[youtube] x: This video is age-restricted and YouTube is requiring account age-verification; some\n{error}")),
            AGE_UNVERIFIED
        );
        assert!(age(format!("{found}ERROR: [youtube] x: Video unavailable\n  File \"a.py\"\n")).ends_with("Video unavailable"));
        assert!(age_restricted(&failure(error, Login::None, "")));
    }

    #[test]
    fn waits_for_release() {
        let now = SystemTime::UNIX_EPOCH + Duration::from_secs(1000);
        assert_eq!(stream_wait(1005.0, now), Some(Duration::from_secs(6)));
        assert_eq!(stream_wait(990.0, now), None);
        assert_eq!(stream_wait(99_999.0, now), Some(MAX_STREAM_WAIT));
    }

    /// yt-dlp darf nur die Kopie ändern, und die verschwindet danach
    #[test]
    fn cookie_copy() {
        let dir = std::env::temp_dir().join(format!("wavely-test-cookies-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let original = dir.join("cookies.txt");
        std::fs::write(&original, "a").unwrap();
        let copy = CookieCopy::new(&original).unwrap();
        let path = copy.0.clone();
        std::fs::write(&path, "b").unwrap();
        drop(copy);
        assert!(!path.exists());
        assert_eq!(std::fs::read_to_string(&original).unwrap(), "a");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Song, bei dem visionos nur m4a hat (Ticket #129): Adresse muss ladbar sein (Netz nötig)
    /// cargo test -- --ignored stream_without_webm
    #[test]
    #[ignore]
    fn stream_without_webm() {
        let dir = std::env::temp_dir().join("wavely-test-stream");
        std::fs::create_dir_all(&dir).unwrap();
        let exe = dir.join("yt-dlp.exe");
        let data = PathBuf::from(std::env::var("APPDATA").unwrap()).join("com.wavely.native");
        std::fs::copy(data.join("bin/yt-dlp.exe"), &exe).unwrap();
        let ytdlp = YtDlp { path: exe, quality: Default::default(), premium_failed: Default::default(), deno_lock: Default::default(), refresh_login: Default::default(), refresh_failed: Default::default() };
        let rt = tokio::runtime::Runtime::new().unwrap();
        for id in ["PMlbB-3uKNM", "dQw4w9WgXcQ"] {
            let info = rt.block_on(ytdlp.audio(id)).unwrap();
            let status = rt
                .block_on(reqwest::Client::new().get(&info.url).header("Range", "bytes=0-1023").send())
                .unwrap()
                .status();
            println!("{id}: {} {} Bytes, erster Abschnitt: {status}", info.mime, info.size);
            assert!(status.is_success());
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// yt-dlp und Deno aus der installierten App in einem eigenen Ordner, Anmeldung frei erfunden
    fn with_fake_login(name: &str) -> (PathBuf, YtDlp) {
        let data = PathBuf::from(std::env::var("APPDATA").unwrap()).join("com.wavely.native/bin");
        let dir = std::env::temp_dir().join(name);
        std::fs::create_dir_all(&dir).unwrap();
        for exe in ["yt-dlp.exe", "deno.exe"] {
            std::fs::copy(data.join(exe), dir.join(exe)).unwrap();
        }
        let mut text = String::from("# Netscape HTTP Cookie File\n");
        for name in ["SAPISID", "__Secure-3PAPISID", "SID", "LOGIN_INFO"] {
            text.push_str(&format!(".youtube.com\tTRUE\t/\tTRUE\t4102444800\t{name}\terfunden\n"));
        }
        let cookies = dir.join("cookies.txt");
        std::fs::write(&cookies, text).unwrap();
        let ytdlp = YtDlp {
            path: dir.join("yt-dlp.exe"),
            quality: Default::default(),
            premium_failed: Default::default(),
            deno_lock: Default::default(),
            refresh_login: Default::default(),
            refresh_failed: Default::default(),
        };
        ytdlp.set_quality(Quality::High, Quality::High, Some(cookies));
        (dir, ytdlp)
    }

    /// Abgelehnte Anmeldung: einmal auffrischen, dann verständlich melden; Cookie-Datei bleibt ganz
    /// (Netz und Deno in der installierten App nötig): cargo test -- --ignored rejected_login_is_refreshed
    #[test]
    #[ignore]
    fn rejected_login_is_refreshed() {
        let (dir, ytdlp) = with_fake_login("wavely-test-rejected");
        let before = std::fs::read_to_string(dir.join("cookies.txt")).unwrap();
        let count = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let counter = count.clone();
        ytdlp.on_refresh_login(Box::new(move || {
            counter.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let (tx, rx) = tokio::sync::oneshot::channel();
            let _ = tx.send(true);
            rx
        }));
        let rt = tokio::runtime::Runtime::new().unwrap();
        for _ in 0..2 {
            assert_eq!(rt.block_on(ytdlp.audio("0NSFaermimM")).err().as_deref(), Some(LOGIN_REJECTED));
        }
        assert_eq!(count.load(std::sync::atomic::Ordering::Relaxed), 1);
        assert_eq!(std::fs::read_to_string(dir.join("cookies.txt")).unwrap(), before);
        assert!(!std::fs::read_dir(&dir).unwrap().flatten().any(|f| f.path().extension().is_some_and(|e| e == "tmp")));
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Adressen des TV-Clients (den nimmt yt-dlp mit Anmeldung) gehen erst nach ein paar Sekunden
    /// (Netz und Deno in der installierten App nötig): cargo test -- --ignored tv_stream_is_released
    #[test]
    #[ignore]
    fn tv_stream_is_released() {
        let (dir, ytdlp) = with_fake_login("wavely-test-tv");
        ytdlp.forget_login();
        let rt = tokio::runtime::Runtime::new().unwrap();
        let deno = dir.join("deno.exe");
        let info = rt.block_on(ytdlp.try_audio("dQw4w9WgXcQ", Login::Age(&deno), "youtube:player_client=tv_samsung")).unwrap();
        let mut request = reqwest::Client::new().get(&info.url).header("Range", "bytes=0-1023");
        for (name, value) in &info.headers {
            request = request.header(name, value);
        }
        assert!(rt.block_on(request.send()).unwrap().status().is_success());
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Ab-18-Song mit Anmeldung (Netz + Anmeldung in Wavely nötig):
    /// cargo test -- --ignored age_restricted_stream
    #[test]
    #[ignore]
    fn age_restricted_stream() {
        let data = PathBuf::from(std::env::var("APPDATA").unwrap()).join("com.wavely.native");
        let dir = std::env::temp_dir().join("wavely-test-age");
        std::fs::create_dir_all(&dir).unwrap();
        let exe = dir.join("yt-dlp.exe");
        std::fs::copy(data.join("bin/yt-dlp.exe"), &exe).unwrap();
        let cookies = dir.join("cookies.txt");
        std::fs::copy(data.join("ytm/cookies.txt"), &cookies).unwrap();
        let ytdlp = YtDlp { path: exe, quality: Default::default(), premium_failed: Default::default(), deno_lock: Default::default(), refresh_login: Default::default(), refresh_failed: Default::default() };
        ytdlp.set_quality(Quality::High, Quality::High, Some(cookies));
        let rt = tokio::runtime::Runtime::new().unwrap();
        let info = rt.block_on(ytdlp.audio("0NSFaermimM"));
        let info = info.unwrap();
        let status = rt
            .block_on(reqwest::Client::new().get(&info.url).header("Range", "bytes=0-1023").send())
            .unwrap()
            .status();
        println!("{} {} Bytes, erster Abschnitt: {status}", info.mime, info.size);
        assert!(status.is_success());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
