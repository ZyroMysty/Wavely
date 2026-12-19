//! Fehlerberichte nach Firebase (Sammlung „errors“): Fehlermeldungen in der App, Lade-Fehler beim
//! Abspielen, Fehler auf Seiten und Abstürze. Abschaltbar unter Einstellungen → Über Wavely.
//! Gleiche Meldungen gehen nur einmal je Start raus, insgesamt höchstens `MAX_PER_RUN`.

use std::{
    collections::HashSet,
    path::PathBuf,
    sync::{Arc, Mutex, OnceLock, Weak},
};

use crate::App;

const MAX_PER_RUN: usize = 30;

static APP: OnceLock<Weak<App>> = OnceLock::new();
static SENT: OnceLock<Mutex<HashSet<String>>> = OnceLock::new();
/// Absturz-Datei: der Absturz wird beim nächsten Start gemeldet
static CRASH_FILE: OnceLock<PathBuf> = OnceLock::new();

/// Beim Start: Absturz-Datei festlegen und Abstürze dort festhalten
pub fn install_panic_hook(data: &std::path::Path) {
    let file = data.join("crash.txt");
    let _ = CRASH_FILE.set(file.clone());
    let default = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let location = info.location().map(|l| format!(" ({}:{})", l.file(), l.line())).unwrap_or_default();
        let message = info
            .payload()
            .downcast_ref::<&str>()
            .map(|s| s.to_string())
            .or_else(|| info.payload().downcast_ref::<String>().cloned())
            .unwrap_or_else(|| "Absturz".into());
        let thread = std::thread::current().name().unwrap_or("?").to_string();
        let _ = std::fs::write(&file, format!("{message}{location} [Thread {thread}, Wavely {}]", env!("CARGO_PKG_VERSION")));
        default(info);
    }));
}

/// App bekannt machen und einen Absturz vom letzten Mal melden
pub fn start(app: &Arc<App>) {
    let _ = APP.set(Arc::downgrade(app));
    let Some(file) = CRASH_FILE.get() else { return };
    if let Ok(text) = std::fs::read_to_string(file) {
        let _ = std::fs::remove_file(file);
        report_with("absturz", &text, None);
    }
}

/// Fehler melden (von überall aus; ohne App oder wenn abgeschaltet passiert nichts)
pub fn report(area: &str, message: &str) {
    report_with(area, message, None);
}

/// Fehler melden, mit eigenem Zusammenhang (sonst: laufender Song und offene Seite)
pub fn report_with(area: &str, message: &str, context: Option<String>) {
    // Adressen nur gekürzt melden: In den Parametern steht u. a. die IP-Adresse
    let message = crate::problem::shorten_urls(message.trim());
    if message.is_empty() || std::env::var_os("WAVELY_TEST_STEPS").is_some() || std::env::var_os("WAVELY_TEST_PLAY").is_some() {
        return;
    }
    let Some(app) = APP.get().and_then(Weak::upgrade) else { return };
    if !app.settings.lock().unwrap().error_reports {
        return;
    }
    {
        let mut sent = SENT.get_or_init(Default::default).lock().unwrap();
        if sent.len() >= MAX_PER_RUN || !sent.insert(format!("{area}\n{message}")) {
            return;
        }
    }
    let area = area.to_string();
    let message = message.to_string();
    let handle = app.rt.clone();
    handle.spawn(async move {
        let context = context.unwrap_or_else(|| {
            let track = app.state.lock().unwrap().current().map(|t| format!("{}:{} „{}“", t.source, t.id, t.title));
            let view = app.view.lock().unwrap().clone();
            match track {
                Some(track) => format!("Seite {view}, Song {track}"),
                None => format!("Seite {view}"),
            }
        });
        let _ = app.account.send_error(&area, &message, &context).await;
    });
}
