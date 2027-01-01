//! Rückblick als Story „Dein Sound“ (Ticket #117): Vollbild-Folien mit Fortschrittsleiste,
//! Farben aus den Covern und den eigenen Top-Songs als leiser Hintergrundmusik. Die laufende
//! Wiedergabe wird dafür unterbrochen und danach mit derselben Warteschlange und Position
//! fortgesetzt. Die Zahlen kommen aus story_stats.rs, die Oberfläche aus ui/story.slint.

use std::{
    rc::Rc,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

use slint::{Color, ComponentHandle, Model, ModelRc, SharedString, VecModel};

use crate::{
    covers,
    player::{Repeat, Track},
    story_stats::{self as stats, Moment, Range, Stats},
    App, Story, StoryItem, StorySource,
};

/// So lange steht eine Folie (die erste etwas kürzer)
const SLIDE_SECONDS: u64 = 7;
const INTRO_SECONDS: u64 = 5;
/// Hintergrundmusik leiser als sonst
const MUSIC_LEVEL: f32 = 0.6;
/// Ersatzfarben, solange (oder falls) kein Cover da ist – dunkel genug für weiße Schrift
const PALETTE: [(u8, u8, u8); 8] =
    [(74, 32, 110), (24, 70, 110), (118, 28, 72), (16, 92, 96), (120, 56, 20), (58, 50, 128), (34, 98, 72), (128, 30, 64)];

/// Warteschlange vor der Story (wird danach wiederhergestellt)
#[derive(Clone)]
pub struct Snapshot {
    pub queue: Vec<Track>,
    pub original: Vec<Track>,
    pub index: Option<usize>,
    pub position: f64,
    pub shuffle: bool,
    pub repeat: Repeat,
    pub auto_from: Option<usize>,
    pub playing: bool,
}

struct Session {
    range: Range,
    slides: Vec<&'static str>,
    index: usize,
    stats: Stats,
    /// Hintergrundmusik: eigene Top-Songs
    music: Vec<Track>,
    /// Bei den Top-Songs schon zum nächsten Song gewechselt
    music_switched: bool,
    music_muted: bool,
    playlist_saved: bool,
}

#[derive(Default)]
pub struct StoryState {
    session: Mutex<Option<Session>>,
    snapshot: Mutex<Option<Snapshot>>,
    /// Gilt für den Zeitgeber der laufenden Folie
    timer: AtomicU64,
    /// Gilt für nachgeladene Cover (alte Story: verwerfen)
    generation: AtomicU64,
    /// Story-Musik läuft: nicht in Statistik, Verlauf und Last.fm
    pub music_active: AtomicBool,
}

/// Folien in Reihenfolge; weggelassen wird, wofür es keine Daten gibt.
/// `discovered`: im Zeitraum zum ersten Mal gehörte Songs (Punkte, points.rs)
fn slides_for(stats: &Stats, discovered: usize) -> Vec<&'static str> {
    let mut slides = vec!["intro", "time", "song"];
    if stats.top_songs.len() >= 2 {
        slides.push("top-songs");
    }
    if !stats.top_artists.is_empty() {
        slides.push("artist");
    }
    if stats.top_artists.len() >= 2 {
        slides.push("top-artists");
    }
    if stats.new_artists.as_ref().is_some_and(|a| !a.is_empty()) {
        slides.push("new");
    }
    if discovered > 0 {
        slides.push("points");
    }
    slides.push("type");
    if stats.moment.is_some() {
        slides.push("moment");
    }
    if stats.several_sources() {
        slides.push("sources");
    }
    slides.push("end");
    slides
}

fn fmt(n: u64) -> String {
    crate::recap::fmt(n)
}

/// Texte der Punkte-Folie: („+340 Punkte“, Hinweis, falls das Punktesammeln erst im Zeitraum begann)
fn points_text(points: i64, started_at: u64, since: u64, offset: i64) -> (String, String) {
    let value = format!("+{} Punkte", fmt(points.max(0) as u64));
    let extra = if started_at > since {
        let (y, m, d) = crate::host::civil_from_days((started_at as i64 + offset).div_euclid(86_400_000));
        format!("Seit {d}.{m}.{y} – da hat das Punktesammeln angefangen")
    } else {
        String::new()
    };
    (value, extra)
}

fn plural(n: u64, one: &str, many: &str) -> String {
    format!("{} {}", fmt(n), if n == 1 { one } else { many })
}

fn source_name(src: &str) -> &str {
    match src {
        "youtube" => "YouTube Music",
        "spotify" => "Spotify",
        "soundcloud" => "SoundCloud",
        "local" => "Lokale Musik",
        other => other,
    }
}

fn source_color(src: &str) -> Color {
    match src {
        "youtube" => Color::from_rgb_u8(0xff, 0x5a, 0x50),
        "spotify" => Color::from_rgb_u8(0x1e, 0xd7, 0x60),
        "soundcloud" => Color::from_rgb_u8(0xff, 0x9a, 0x3c),
        "local" => Color::from_rgb_u8(0x8a, 0xb4, 0xff),
        _ => Color::from_rgb_u8(0xe0, 0xe0, 0xe0),
    }
}

/// Texte der Folien (ohne Oberfläche, damit testbar)
pub struct Texts {
    pub intro: String,
    pub range_short: String,
    pub hours: String,
    pub compare: String,
    pub compare_sign: i32,
    pub days: String,
    pub song_value: String,
    pub song_extra: String,
    pub artist_value: String,
    pub artist_extra: String,
    pub type_extra: String,
    pub moment_kind: &'static str,
    pub moment_text: String,
    pub playlist_name: String,
}

pub fn texts(stats: &Stats, range: Range, now: u64, offset: i64) -> Texts {
    let today = (now as i64 + offset).div_euclid(86_400_000);
    let (year, month, day) = crate::host::civil_from_days(today);
    let (intro, range_short, previous) = match range {
        Range::Month => ("Deine letzten 30 Tage in Wavely".to_string(), "Letzte 30 Tage".to_string(), "in den 30 Tagen davor"),
        Range::Year => (format!("Dein Jahr {year} in Wavely – bis heute"), year.to_string(), "im Vorjahr bis zum selben Tag"),
        Range::All => ("Alles, was du in Wavely gehört hast".to_string(), "Insgesamt".to_string(), ""),
    };
    let minutes = stats.minutes();
    let hours = minutes as f64 / 60.0;
    let hours = if minutes < 60 {
        "Jede Minute zählt.".to_string()
    } else if hours < 10.0 {
        format!("Das sind {} Stunden.", format!("{:.1}", hours).replace('.', ","))
    } else if hours >= 48.0 {
        format!("Das sind {} Stunden – mehr als {} ganze Tage am Stück.", fmt(hours.round() as u64), fmt((hours / 24.0).floor() as u64))
    } else {
        format!("Das sind {} Stunden.", fmt(hours.round() as u64))
    };
    let (compare, compare_sign) = match stats.change_percent() {
        Some(p) if p > 0 => (format!("{} % mehr als {previous}", fmt(p as u64)), 1),
        Some(p) if p < 0 => (format!("{} % weniger als {previous}", fmt(p.unsigned_abs())), -1),
        Some(_) => (format!("Genauso viel wie {previous}"), 0),
        None => (String::new(), 0),
    };
    let days = format!(
        "An {} hast du Musik gehört · {} von {}",
        plural(stats.days as u64, "Tag", "Tagen"),
        plural(stats.song_count as u64, "Song", "verschiedene Songs"),
        plural(stats.artist_count as u64, "Künstler", "Künstlern")
    );
    let top = &stats.top_songs[0];
    let song_value = format!("{}× gehört", fmt(top.plays));
    let song_extra = if top.plays >= 2 { format!("Am häufigsten {}", crate::recap::WEEKDAYS_LONG[stats.top_song_weekday]) } else { String::new() };
    let (artist_value, artist_extra) = match stats.top_artists.first() {
        Some(a) => (
            format!("{} Minuten", fmt(a.seconds / 60)),
            format!("{} · {} deiner Hörzeit", plural(a.songs as u64, "Song", "verschiedene Songs"), percent(a.seconds, stats.seconds)),
        ),
        None => (String::new(), String::new()),
    };
    let type_extra = format!("Am meisten hörst du um {} Uhr.", stats.peak_hour);
    let (moment_kind, moment_text) = match &stats.moment {
        Some(Moment::Earworm { plays, day, .. }) => {
            let (y, m, d) = crate::host::civil_from_days(*day);
            ("earworm", format!("{}× an einem Tag – am {d}.{m}.{y}", fmt(*plays)))
        }
        Some(Moment::Comeback { days, plays, .. }) => (
            "comeback",
            if *plays >= 2 {
                format!("Nach {days} Tagen Pause wieder da – und schon {}× gehört", fmt(*plays))
            } else {
                format!("Nach {days} Tagen Pause wieder gehört")
            },
        ),
        None => ("", String::new()),
    };
    let playlist_name = match range {
        Range::Month => format!("Dein Sound · 30 Tage bis {day}.{month}.{year}"),
        Range::Year => format!("Dein Sound · {year}"),
        Range::All => format!("Dein Sound · Insgesamt ({day}.{month}.{year})"),
    };
    Texts {
        intro,
        range_short,
        hours,
        compare,
        compare_sign,
        days,
        song_value,
        song_extra,
        artist_value,
        artist_extra,
        type_extra,
        moment_kind,
        moment_text,
        playlist_name,
    }
}

/// Ecken abrunden (`radius`: Anteil der Kantenlänge, 0,5 = Kreis). Der Software-Renderer schneidet
/// Bilder nicht rund zu, darum gleich in den Pixeln (mit weicher Kante).
pub fn rounded(image: slint::Image, radius: f32) -> slint::Image {
    let Some(mut pixels) = image.to_rgba8() else { return image };
    let (w, h) = (pixels.width() as usize, pixels.height() as usize);
    round_corners(pixels.make_mut_bytes(), w, h, radius);
    slint::Image::from_rgba8(pixels)
}

fn round_corners(bytes: &mut [u8], w: usize, h: usize, radius: f32) {
    let r = radius * w.min(h) as f32;
    if r < 0.5 {
        return;
    }
    for y in 0..h {
        for x in 0..w {
            let (px, py) = (x as f32 + 0.5, y as f32 + 0.5);
            let (cx, cy) = (px.clamp(r, w as f32 - r), py.clamp(r, h as f32 - r));
            let distance = ((px - cx).powi(2) + (py - cy).powi(2)).sqrt();
            let coverage = (r - distance + 0.5).clamp(0.0, 1.0);
            if coverage < 1.0 {
                let a = &mut bytes[(y * w + x) * 4 + 3];
                *a = (*a as f32 * coverage).round() as u8;
            }
        }
    }
}

/// Anteil in Prozent; „unter 1 %“ statt „0 %“
fn percent(part: u64, total: u64) -> String {
    match (part * 100) / total.max(1) {
        0 if part > 0 => "unter 1 %".to_string(),
        p => format!("{p} %"),
    }
}

fn item(title: &str, subtitle: &str, value: String) -> StoryItem {
    StoryItem { title: title.into(), subtitle: subtitle.into(), value: value.into(), cover: Default::default(), has_cover: false }
}

/// Wo im Fenster das Abschlussbild liegt (logische Pixel), passend zu EndSlide in story.slint
fn card_rect(width: f32, height: f32) -> (f32, f32, f32, f32) {
    let ch = (height - 190.0).min(660.0);
    let cw = ch * 0.72;
    ((width - cw) / 2.0, 60.0, cw, ch)
}

impl App {
    pub fn story_is_open(&self) -> bool {
        self.story.session.lock().unwrap().is_some()
    }

    /// Story-Musik läuft (dann nichts in Statistik, Verlauf und Last.fm)
    pub fn story_music_active(&self) -> bool {
        self.story.music_active.load(Ordering::SeqCst)
    }

    /// Warteschlange von vor der Story (fürs Speichern beim Beenden während der Story)
    pub fn story_snapshot(&self) -> Option<Snapshot> {
        self.story.snapshot.lock().unwrap().clone()
    }

    pub fn story_open(self: &Arc<Self>, range_id: &str) {
        if self.story_is_open() {
            return;
        }
        // Laufenden Song mitzählen
        self.stats_flush();
        let range = Range::parse(range_id);
        let now = crate::store::now_ms();
        let offset = crate::host::local_offset_ms();
        let plays: Vec<stats::Play> = self.store.load_plays(0).iter().map(stats::Play::from_value).collect();
        let Some(data) = stats::compute(&plays, stats::period(range, now, offset), offset) else {
            self.toast("Für diesen Zeitraum gibt es noch keine Daten.", false);
            return;
        };
        let texts = texts(&data, range, now, offset);
        let span = stats::period(range, now, offset);
        let (discovered, points) =
            if self.settings.lock().unwrap().module_on("points") { self.points.discovered(span.since, span.until) } else { (0, 0) };
        let points_text = points_text(points, self.points.started_at(), span.since, offset);
        let slides = slides_for(&data, discovered);
        let music: Vec<Track> = data.top_songs.iter().take(5).map(|s| s.play.track()).collect();
        let generation = self.story.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let fill = Fill::new(&data, &slides);
        *self.story.session.lock().unwrap() = Some(Session {
            range,
            slides: slides.clone(),
            index: 0,
            stats: data.clone(),
            music: music.clone(),
            music_switched: false,
            music_muted: false,
            playlist_saved: false,
        });
        // Im Gemeinsam-hören-Raum keine eigene Musik (würde den Raum umschalten)
        let with_music = !music.is_empty() && self.room.lock().unwrap().is_none();
        let app = self.clone();
        self.ui(move |ui| {
            app.story_fill(ui, &data, &texts, &slides, fill, generation);
            let s = ui.global::<Story>();
            s.set_points_songs(discovered.min(i32::MAX as usize) as i32);
            s.set_points_text(points_text.0.into());
            s.set_points_extra(points_text.1.into());
            s.set_music_on(with_music);
            s.set_music_muted(false);
            s.set_capturing(false);
            s.set_open(true);
            app.story_show(0);
            if with_music {
                app.story_music_start(music);
            }
        });
    }

    /// Daten in die Oberfläche (im UI-Thread)
    fn story_fill(self: &Arc<Self>, ui: &crate::AppWindow, data: &Stats, t: &Texts, slides: &[&'static str], fill: Fill, generation: u64) {
        let s = ui.global::<Story>();
        s.set_slides(ModelRc::from(Rc::new(VecModel::from(slides.iter().map(|k| SharedString::from(*k)).collect::<Vec<_>>()))));
        s.set_index(0);
        let colors: Vec<Color> = (0..slides.len()).map(|i| {
            let (r, g, b) = PALETTE[i % PALETTE.len()];
            Color::from_rgb_u8(r, g, b)
        }).collect();
        s.set_colors(ModelRc::from(Rc::new(VecModel::from(colors))));
        s.set_intro_text(t.intro.clone().into());
        s.set_range_short(t.range_short.clone().into());
        s.set_minutes(data.minutes().min(i32::MAX as u64) as i32);
        s.set_hours_text(t.hours.clone().into());
        s.set_compare_text(t.compare.clone().into());
        s.set_compare_sign(t.compare_sign);
        s.set_days_text(t.days.clone().into());

        let top = &data.top_songs[0].play;
        s.set_song(item(&top.title, &top.artist, t.song_value.clone()));
        s.set_song_extra(t.song_extra.clone().into());
        let songs: Vec<StoryItem> =
            data.top_songs.iter().take(5).map(|x| item(&x.play.title, &x.play.artist, format!("{}×", fmt(x.plays)))).collect();
        let artists: Vec<StoryItem> = data
            .top_artists
            .iter()
            .take(5)
            .map(|a| item(&a.name, &plural(a.songs as u64, "Song", "Songs"), format!("{} Min.", fmt(a.seconds / 60))))
            .collect();
        if let Some(a) = data.top_artists.first() {
            s.set_artist(item(&a.name, "", t.artist_value.clone()));
        }
        s.set_artist_extra(t.artist_extra.clone().into());
        let new: Vec<&stats::ArtistStat> = data.new_artists.iter().flatten().take(3).collect();
        s.set_new_count(data.new_artists.as_ref().map_or(0, |a| a.len()) as i32);
        let new_items: Vec<StoryItem> = new.iter().map(|a| item(&a.name, "", String::new())).collect();

        s.set_type_title(data.listener_type.title().into());
        s.set_type_text(data.listener_type.text().into());
        s.set_type_extra(t.type_extra.clone().into());
        let max = *data.hours.iter().max().unwrap_or(&1) as f32;
        s.set_hours(ModelRc::from(Rc::new(VecModel::from(data.hours.iter().map(|h| *h as f32 / max.max(1.0)).collect::<Vec<_>>()))));
        s.set_peak_hour(data.peak_hour as i32);

        s.set_moment_kind(t.moment_kind.into());
        s.set_moment_text(t.moment_text.clone().into());
        if let Some(Moment::Earworm { song, .. } | Moment::Comeback { song, .. }) = &data.moment {
            s.set_moment(item(&song.title, &song.artist, String::new()));
        }

        let total = data.seconds.max(1) as f32;
        let mut start = 0.0;
        let sources: Vec<StorySource> = data
            .sources
            .iter()
            .map(|(src, secs)| {
                let share = *secs as f32 / total;
                let entry = StorySource {
                    name: source_name(src).into(),
                    label: format!("{} · {} Min.", percent(*secs, data.seconds), fmt(secs / 60)).into(),
                    share,
                    start,
                    color: source_color(src),
                };
                start += share;
                entry
            })
            .collect();
        s.set_sources(ModelRc::from(Rc::new(VecModel::from(sources))));

        // Listen mit Covern
        let id = |r: &StoryItem| r.title.clone();
        type Set = fn(&mut StoryItem, slint::Image);
        let square: Set = |r, image| {
            r.cover = rounded(image, 0.08);
            r.has_cover = true;
        };
        let round: Set = |r, image| {
            r.cover = rounded(image, 0.5);
            r.has_cover = true;
        };
        let lists: [(Vec<StoryItem>, Vec<Option<String>>, u32, Set, fn(&Story, ModelRc<StoryItem>)); 4] = [
            (songs.clone(), fill.song_art.clone(), 128, square, |s, m| s.set_top_songs(m)),
            (songs, fill.song_art.clone(), 192, square, |s, m| s.set_intro_covers(m)),
            (artists, fill.artist_art.clone(), 128, round, |s, m| s.set_top_artists(m)),
            (new_items, fill.new_art.clone(), 256, round, |s, m| s.set_new_artists(m)),
        ];
        for (items, urls, size, set, put) in lists {
            let model = Rc::new(VecModel::from(items));
            put(&s, ModelRc::from(model.clone()));
            let urls = urls.into_iter().enumerate().filter_map(|(i, u)| u.map(|u| (i, u))).collect();
            covers::fill_with(self, &model, urls, size, id, set);
        }

        // Große Bilder
        let singles: [(Option<String>, f32, fn(&Story) -> StoryItem, fn(&Story, StoryItem)); 3] = [
            (fill.song_art.first().cloned().flatten(), 0.05, |s| s.get_song(), |s, i| s.set_song(i)),
            (fill.artist_art.first().cloned().flatten(), 0.5, |s| s.get_artist(), |s, i| s.set_artist(i)),
            (fill.moment_art.clone(), 0.05, |s| s.get_moment(), |s, i| s.set_moment(i)),
        ];
        for (url, radius, get, put) in singles {
            let Some(url) = url else { continue };
            let app = self.clone();
            self.covers.load(self, url, 480, move |image| {
                if app.story.generation.load(Ordering::SeqCst) != generation {
                    return;
                }
                let Some(ui) = app.ui.upgrade() else { return };
                let s = ui.global::<Story>();
                let mut item = get(&s);
                item.cover = rounded(image, radius);
                item.has_cover = true;
                put(&s, item);
            });
        }

        // Hintergrundfarben aus den Covern
        for (i, url) in fill.slide_art.into_iter().enumerate() {
            let Some(url) = url else { continue };
            let app = self.clone();
            self.covers.load(self, url, 48, move |image| {
                if app.story.generation.load(Ordering::SeqCst) != generation {
                    return;
                }
                let Some(pixels) = image.to_rgba8() else { return };
                let Some((r, g, b)) = stats::cover_color(pixels.as_bytes()) else { return };
                let Some(ui) = app.ui.upgrade() else { return };
                let colors = ui.global::<Story>().get_colors();
                if i < colors.row_count() {
                    colors.set_row_data(i, Color::from_rgb_u8(r, g, b));
                }
            });
        }
    }

    /// Folie zeigen und den Zeitgeber für die nächste stellen (im UI-Thread)
    fn story_show(self: &Arc<Self>, index: usize) {
        let (kind, last, switch) = {
            let mut session = self.story.session.lock().unwrap();
            let Some(session) = session.as_mut() else { return };
            let index = index.min(session.slides.len() - 1);
            session.index = index;
            let kind = session.slides[index];
            // Bei den Top-Songs wechselt die Musik zum zweiten Song
            let switch = kind == "top-songs" && !session.music_switched && session.music.len() > 1;
            if switch {
                session.music_switched = true;
            }
            (kind, index + 1 == session.slides.len(), switch)
        };
        let seconds = if last { 0 } else if kind == "intro" { INTRO_SECONDS } else { SLIDE_SECONDS };
        if let Some(ui) = self.ui.upgrade() {
            let s = ui.global::<Story>();
            s.set_slide_duration(Duration::from_secs(seconds).as_millis() as i64);
            s.set_index(index as i32);
        }
        let token = self.story.timer.fetch_add(1, Ordering::SeqCst) + 1;
        if seconds > 0 {
            let app = self.clone();
            slint::Timer::single_shot(Duration::from_secs(seconds), move || {
                if app.story.timer.load(Ordering::SeqCst) == token {
                    app.story_next();
                }
            });
        }
        if switch && self.story_music_active() {
            self.story_music_play(1);
        }
    }

    pub fn story_next(self: &Arc<Self>) {
        let next = self.story.session.lock().unwrap().as_ref().map(|s| (s.index + 1, s.slides.len()));
        let Some((next, count)) = next else { return };
        if next < count {
            self.story_show(next);
        }
    }

    pub fn story_previous(self: &Arc<Self>) {
        let index = self.story.session.lock().unwrap().as_ref().map(|s| s.index);
        if let Some(index) = index {
            self.story_show(index.saturating_sub(1));
        }
    }

    /// Tasten während der Story: → / Leertaste weiter, ← zurück, Esc beendet
    pub fn story_key(self: &Arc<Self>, key: &str) -> bool {
        match key {
            "right" | "space" | "\n" => self.story_next(),
            "left" => self.story_previous(),
            "\u{1b}" => self.story_close(),
            _ => {}
        }
        // Andere Tastenkürzel (Lautstärke, Vorspulen …) gelten während der Story nicht
        true
    }

    pub fn story_close(self: &Arc<Self>) {
        if self.story.session.lock().unwrap().take().is_none() {
            return;
        }
        self.story.timer.fetch_add(1, Ordering::SeqCst);
        self.story.generation.fetch_add(1, Ordering::SeqCst);
        if let Some(ui) = self.ui.upgrade() {
            let s = ui.global::<Story>();
            s.set_open(false);
            // Bilder freigeben
            s.set_top_songs(Default::default());
            s.set_top_artists(Default::default());
            s.set_intro_covers(Default::default());
            s.set_new_artists(Default::default());
            s.set_song(Default::default());
            s.set_artist(Default::default());
            s.set_moment(Default::default());
        }
        self.story_music_stop();
        self.force_full_repaint();
    }

    // --- Hintergrundmusik ----------------------------------------------------

    fn story_music_start(self: &Arc<Self>, music: Vec<Track>) {
        {
            let s = self.state.lock().unwrap();
            *self.story.snapshot.lock().unwrap() = Some(Snapshot {
                queue: s.queue.clone(),
                original: s.original.clone(),
                index: s.index,
                position: s.position,
                shuffle: s.shuffle,
                repeat: s.repeat,
                auto_from: s.auto_from,
                playing: s.playing || s.loading,
            });
        }
        self.story.music_active.store(true, Ordering::SeqCst);
        {
            let mut s = self.state.lock().unwrap();
            s.original = music.clone();
            s.queue = music;
            s.shuffle = false;
            s.repeat = Repeat::All;
            s.auto_from = None;
        }
        self.story_apply_gain();
        self.story_music_play(0);
    }

    /// Song `i` der Story-Musik ab einer schönen Stelle (nicht ganz vom Anfang)
    fn story_music_play(self: &Arc<Self>, i: usize) {
        let duration = self.state.lock().unwrap().queue.get(i).map(|t| t.duration).unwrap_or(0.0);
        let start = if duration > 90.0 { (duration * 0.3).min(60.0).floor() } else { 0.0 };
        self.load(i, start);
    }

    fn story_apply_gain(self: &Arc<Self>) {
        let muted_story = self.story.session.lock().unwrap().as_ref().is_some_and(|s| s.music_muted);
        let gain = {
            let s = self.state.lock().unwrap();
            crate::player::gain(s.volume, s.muted)
        };
        self.engine.set_gain(if muted_story { 0.0 } else { gain * MUSIC_LEVEL });
    }

    pub fn story_toggle_music(self: &Arc<Self>) {
        let muted = {
            let mut session = self.story.session.lock().unwrap();
            let Some(session) = session.as_mut() else { return };
            session.music_muted = !session.music_muted;
            session.music_muted
        };
        self.story_apply_gain();
        #[cfg(windows)]
        if self.spotify_active() {
            self.spotify_command(if muted { "pause" } else { "resume" }, 0.0);
        }
        if let Some(ui) = self.ui.upgrade() {
            ui.global::<Story>().set_music_muted(muted);
        }
    }

    /// Story-Musik beenden und die vorige Wiedergabe genau so wiederherstellen
    fn story_music_stop(self: &Arc<Self>) {
        let Some(snap) = self.story.snapshot.lock().unwrap().take() else { return };
        self.story.music_active.store(false, Ordering::SeqCst);
        *self.preload_key.lock().unwrap() = None;
        *self.preloaded.lock().unwrap() = None;
        let gain = {
            let mut s = self.state.lock().unwrap();
            s.queue = snap.queue;
            s.original = snap.original;
            s.index = snap.index.filter(|i| *i < s.queue.len());
            s.position = snap.position;
            s.shuffle = snap.shuffle;
            s.repeat = snap.repeat;
            s.auto_from = snap.auto_from;
            s.duration = s.current().map(|t| t.duration).unwrap_or(0.0);
            s.playing = false;
            s.loading = false;
            s.error = None;
            crate::player::gain(s.volume, s.muted)
        };
        self.engine.set_gain(gain);
        let resume = self.state.lock().unwrap().index.filter(|_| snap.playing);
        match resume {
            Some(i) => self.load(i, snap.position),
            None => {
                // Angehalten lassen: beim nächsten „Abspielen“ an der alten Stelle laden
                self.engine.send(crate::audio::Command::Stop);
                #[cfg(windows)]
                self.spotify_stop();
                self.state.lock().unwrap().generation = 0;
                self.sync_player();
            }
        }
        self.sync_queue();
        self.save_resume();
    }

    // --- Abschluss ----------------------------------------------------------

    /// Abschlussbild als Pixel (im UI-Thread)
    pub fn story_card_image(self: &Arc<Self>) -> Option<image::RgbaImage> {
        let ui = self.ui.upgrade()?;
        let s = ui.global::<Story>();
        s.set_capturing(true);
        let shot = ui.window().take_snapshot();
        s.set_capturing(false);
        let shot = shot.ok()?;
        let full = image::RgbaImage::from_raw(shot.width(), shot.height(), shot.as_bytes().to_vec())?;
        let scale = ui.window().scale_factor();
        let (x, y, w, h) = card_rect(shot.width() as f32 / scale, shot.height() as f32 / scale);
        let px = |v: f32| (v * scale).round().max(0.0) as u32;
        let (x, y) = (px(x).min(full.width().saturating_sub(1)), px(y).min(full.height().saturating_sub(1)));
        let (w, h) = (px(w).min(full.width() - x), px(h).min(full.height() - y));
        (w > 0 && h > 0).then(|| image::imageops::crop_imm(&full, x, y, w, h).to_image())
    }

    pub fn story_share_save(self: &Arc<Self>) {
        let Some(image) = self.story_card_image() else {
            self.toast("Das Bild konnte nicht erstellt werden.", true);
            return;
        };
        let name = self.story.session.lock().unwrap().as_ref().map(|s| texts_name(s)).unwrap_or_else(|| "Dein Sound".into());
        let app = self.clone();
        // Dateiauswahl blockiert: eigener Thread
        std::thread::spawn(move || {
            let Some(path) = rfd::FileDialog::new()
                .set_title("Bild speichern")
                .set_file_name(format!("{}.png", name.replace([':', '/', '\\', '?', '*', '"', '<', '>', '|'], "-")))
                .add_filter("PNG-Bild", &["png"])
                .save_file()
            else {
                return;
            };
            let path = if path.extension().is_none() { path.with_extension("png") } else { path };
            match image.save_with_format(&path, image::ImageFormat::Png) {
                Ok(()) => app.toast("Bild gespeichert", false),
                Err(e) => app.toast(&format!("Bild konnte nicht gespeichert werden: {e}"), true),
            }
        });
    }

    pub fn story_share_copy(self: &Arc<Self>) {
        let Some(image) = self.story_card_image() else {
            self.toast("Das Bild konnte nicht erstellt werden.", true);
            return;
        };
        let (width, height) = (image.width() as usize, image.height() as usize);
        let copied = arboard::Clipboard::new()
            .and_then(|mut c| c.set_image(arboard::ImageData { width, height, bytes: image.into_raw().into() }))
            .is_ok();
        if copied {
            self.toast("Bild kopiert – du kannst es jetzt einfügen", false);
        } else {
            self.toast("Das Bild konnte nicht kopiert werden.", true);
        }
    }

    pub fn story_save_playlist(self: &Arc<Self>) {
        let (name, tracks, saved) = {
            let mut session = self.story.session.lock().unwrap();
            let Some(session) = session.as_mut() else { return };
            let saved = std::mem::replace(&mut session.playlist_saved, true);
            (texts_name(session), session.stats.top_songs.iter().take(20).map(|s| s.play.track()).collect::<Vec<_>>(), saved)
        };
        if saved {
            self.toast(&format!("„{name}“ ist schon gespeichert"), false);
            return;
        }
        self.playlist_create(&name, tracks);
        self.toast(&format!("Playlist „{name}“ gespeichert"), false);
    }

    pub fn story_replay(self: &Arc<Self>) {
        self.story_show(0);
    }
}

fn texts_name(session: &Session) -> String {
    let now = crate::store::now_ms();
    texts(&session.stats, session.range, now, crate::host::local_offset_ms()).playlist_name
}

/// Bild-Adressen für Listen und Folienfarben
struct Fill {
    song_art: Vec<Option<String>>,
    artist_art: Vec<Option<String>>,
    new_art: Vec<Option<String>>,
    moment_art: Option<String>,
    /// Je Folie das Cover, aus dem die Hintergrundfarbe kommt
    slide_art: Vec<Option<String>>,
}

impl Fill {
    fn new(data: &Stats, slides: &[&'static str]) -> Self {
        let cover = |p: &stats::Play| covers::cover_url(&p.track());
        let song_art: Vec<Option<String>> = data.top_songs.iter().take(5).map(|s| cover(&s.play)).collect();
        let artist_art: Vec<Option<String>> = data.top_artists.iter().take(5).map(|a| a.art.clone()).collect();
        let new_art: Vec<Option<String>> = data.new_artists.iter().flatten().take(3).map(|a| a.art.clone()).collect();
        let moment_art = match &data.moment {
            Some(Moment::Earworm { song, .. } | Moment::Comeback { song, .. }) => cover(song),
            None => None,
        };
        // Folien ohne eigenes Bild: reihum die Cover der Top-Songs
        let pick = |n: usize| song_art.iter().flatten().nth(n % song_art.iter().flatten().count().max(1)).cloned();
        let slide_art = slides
            .iter()
            .enumerate()
            .map(|(i, kind)| match *kind {
                "intro" | "song" | "end" => song_art.first().cloned().flatten(),
                "top-songs" => song_art.get(1).cloned().flatten().or_else(|| pick(0)),
                "artist" | "top-artists" => artist_art.first().cloned().flatten(),
                "new" => new_art.first().cloned().flatten(),
                "moment" => moment_art.clone(),
                _ => pick(i),
            })
            .collect();
        Self { song_art, artist_art, new_art, moment_art, slide_art }
    }
}

/// Knöpfe der Story verbinden (einmal beim Start)
pub fn wire(app: &Arc<App>, ui: &crate::AppWindow) {
    let s = ui.global::<Story>();
    let a = app.clone();
    s.on_next(move || a.story_next());
    let a = app.clone();
    s.on_previous(move || a.story_previous());
    let a = app.clone();
    s.on_close(move || a.story_close());
    let a = app.clone();
    s.on_share_save(move || a.story_share_save());
    let a = app.clone();
    s.on_share_copy(move || a.story_share_copy());
    let a = app.clone();
    s.on_save_playlist(move || a.story_save_playlist());
    let a = app.clone();
    s.on_replay(move || a.story_replay());
    let a = app.clone();
    s.on_toggle_music(move || a.story_toggle_music());
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::story_stats::{compute, period, Play};

    const DAY: u64 = 86_400_000;
    const NOW: u64 = 1_796_385_600_000; // 4.12.2026, 12 Uhr UTC

    fn play(t: u64, s: u64, id: &str, artist: &str, src: &str) -> Play {
        Play { t, s, src: src.into(), id: id.into(), title: format!("Song {id}"), artist: artist.into(), ..Default::default() }
    }

    #[test]
    fn slides_skip_what_is_missing() {
        let one = compute(&[play(NOW - DAY, 120, "a", "A", "youtube")], period(Range::Month, NOW, 0), 0).unwrap();
        assert_eq!(slides_for(&one, 0), ["intro", "time", "song", "artist", "type", "end"]);
        assert_eq!(slides_for(&one, 3), ["intro", "time", "song", "artist", "points", "type", "end"]);
        let plays = vec![
            play(NOW - 200 * DAY, 120, "a", "A", "youtube"),
            play(NOW - DAY, 120, "a", "A", "youtube"),
            play(NOW - DAY + 1, 120, "b", "B", "local"),
        ];
        let many = compute(&plays, period(Range::Month, NOW, 0), 0).unwrap();
        assert_eq!(slides_for(&many, 0), ["intro", "time", "song", "top-songs", "artist", "top-artists", "new", "type", "moment", "sources", "end"]);
    }

    #[test]
    fn points_slide_texts() {
        assert_eq!(points_text(3400, 0, NOW - 30 * DAY, 0), ("+3.400 Punkte".to_string(), String::new()));
        let started = NOW - 3 * DAY;
        assert_eq!(points_text(20, started, NOW - 30 * DAY, 0).1, "Seit 1.12.2026 – da hat das Punktesammeln angefangen");
    }

    #[test]
    fn texts_read_well() {
        let plays = vec![
            play(NOW - 40 * DAY, 3000, "a", "A", "youtube"),
            play(NOW - DAY, 4500, "a", "A", "youtube"),
            play(NOW - 2 * DAY, 900, "a", "A", "youtube"),
        ];
        let data = compute(&plays, period(Range::Month, NOW, 0), 0).unwrap();
        let t = texts(&data, Range::Month, NOW, 0);
        assert_eq!(t.hours, "Das sind 1,5 Stunden.");
        assert_eq!(t.compare, "80 % mehr als in den 30 Tagen davor");
        assert_eq!(t.compare_sign, 1);
        assert_eq!(t.song_value, "2× gehört");
        assert_eq!(t.days, "An 2 Tagen hast du Musik gehört · 1 Song von 1 Künstler");
        assert_eq!(t.playlist_name, "Dein Sound · 30 Tage bis 4.12.2026");
        let year = texts(&data, Range::Year, NOW, 0);
        assert_eq!(year.intro, "Dein Jahr 2026 in Wavely – bis heute");
        assert_eq!(year.playlist_name, "Dein Sound · 2026");
    }

    #[test]
    fn corners_become_transparent() {
        let mut px = vec![255u8; 10 * 10 * 4];
        round_corners(&mut px, 10, 10, 0.5);
        assert_eq!(px[3], 0, "Ecke durchsichtig");
        assert_eq!(px[(5 * 10 + 5) * 4 + 3], 255, "Mitte bleibt");
        assert_eq!(percent(0, 100), "0 %");
        assert_eq!(percent(1, 1000), "unter 1 %");
        assert_eq!(percent(25, 100), "25 %");
    }

    #[test]
    fn card_fits_window() {
        let (x, y, w, h) = card_rect(1280.0, 800.0);
        assert_eq!((y, h), (60.0, 610.0));
        assert!((w - 439.2).abs() < 0.01);
        assert!((x - (1280.0 - w) / 2.0).abs() < 0.01);
        let (_, _, _, h) = card_rect(1920.0, 1200.0);
        assert_eq!(h, 660.0);
    }
}
