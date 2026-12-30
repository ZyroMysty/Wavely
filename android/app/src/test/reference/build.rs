//! Schneidet die Rechenteile aus `native/src` heraus (ohne Oberfläche), damit die Vergleichswerte
//! immer aus dem echten Code stammen. Fehlt eine Marke, bricht der Bau ab.
use std::{env, fs, path::Path};

fn cut<'a>(text: &'a str, from: &str, to: &str) -> &'a str {
    let start = text.find(from).unwrap_or_else(|| panic!("nicht gefunden: {from}"));
    let end = text[start..].find(to).unwrap_or_else(|| panic!("nicht gefunden: {to}"));
    &text[start..start + end]
}

fn function(text: &str, head: &str) -> String {
    format!("{}\n}}\n", cut(text, head, "\n}\n"))
}

fn main() {
    let native = Path::new(&env::var("CARGO_MANIFEST_DIR").unwrap()).join("../../../../../native/src");
    println!("cargo:rerun-if-changed={}", native.display());
    let read = |name: &str| fs::read_to_string(native.join(name)).unwrap().replace("\r\n", "\n");
    let write = |name: &str, text: String| fs::write(Path::new(&env::var("OUT_DIR").unwrap()).join(name), text).unwrap();
    // Module mit eigenem Doc-Kommentar (`//!`) lassen sich nicht per include! einbinden
    let whole = |name: &str| read(name).lines().filter(|l| !l.starts_with("//!")).collect::<Vec<_>>().join("\n");
    write("dedupe.rs", whole("dedupe.rs"));
    write("story_stats.rs", whole("story_stats.rs"));
    write("challenges.rs", whole("challenges.rs"));

    let points = read("points.rs");
    write("points.rs", format!("{}{}\n{}", cut(&points, "/// Grund: Song zum ersten Mal", "/// Hinweis am Eintrag"), cut(&points, "pub(crate) const DAY", "\n"), cut(&points, "// --- Buchungsliste", "// --- Zustand in der App")));
    let account = read("account.rs");
    write("account.rs", ["pub fn fnv_hash", "fn to_base36", "pub fn play_key"].map(|f| function(&account, f)).concat());
    let host = read("host.rs");
    write("host.rs", ["pub fn days_from_civil", "pub fn civil_from_days"].map(|f| function(&host, f)).concat());
    write("wavely.rs", function(&read("wavely.rs"), "pub(crate) fn first_artist"));
    let recap = read("recap.rs");
    write("recap.rs", format!("{}{}", cut(&recap, "pub const WEEKDAYS_LONG", "fn since"), function(&recap, "pub fn fmt")));
    let story = read("story.rs");
    write("story.rs", format!("{}{}{}", cut(&story, "fn slides_for", "fn source_name"), cut(&story, "pub struct Texts", "/// Ecken abrunden"), function(&story, "fn percent")));
}
