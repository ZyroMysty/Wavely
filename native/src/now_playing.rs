//! Große Ansicht des laufenden Songs: Klick auf den Titel in der Player-Leiste. Liegt über Seitenleiste
//! und Seite; Player-Leiste, Warteschlange und Liedtext bleiben daneben bedienbar.

use std::sync::Arc;

use slint::{Color, ComponentHandle, Image};

use crate::{story::rounded, story_stats::cover_color, App, AppWindow, Player};

/// Pixel des großen Covers (höchstens 560 logische Pixel breit)
const SIZE: u32 = 720;

impl App {
    /// Nur im UI-Thread aussagekräftig
    pub fn is_expanded(&self) -> bool {
        self.ui.upgrade().is_some_and(|ui| ui.global::<Player>().get_expanded())
    }

    pub fn toggle_expanded(self: &Arc<Self>) {
        self.set_expanded(!self.is_expanded());
    }

    /// Ansicht öffnen oder schließen (im UI-Thread)
    pub fn set_expanded(self: &Arc<Self>, on: bool) {
        let Some(ui) = self.ui.upgrade() else { return };
        let p = ui.global::<Player>();
        if p.get_expanded() == on || (on && !p.get_has_track()) {
            return;
        }
        p.set_expanded(on);
        self.sync_now_playing(&ui);
        self.force_full_repaint();
    }

    /// Großes Cover zum laufenden Song (nur solange die Ansicht offen ist)
    pub fn sync_now_playing(self: &Arc<Self>, ui: &AppWindow) {
        let p = ui.global::<Player>();
        if p.get_expanded() && !p.get_has_track() {
            p.set_expanded(false);
        }
        let url = if p.get_expanded() { self.player_cover.lock().unwrap().clone() } else { None };
        {
            let mut shown = self.big_cover.lock().unwrap();
            if *shown == url {
                return;
            }
            *shown = url.clone();
        }
        p.set_has_big_cover(false);
        // Speicher freigeben
        p.set_big_cover(Image::default());
        let Some(url) = url else { return };
        let app = self.clone();
        self.covers.load_large(self, url.clone(), SIZE, move |image| {
            // Inzwischen ein anderer Song oder geschlossen
            if app.big_cover.lock().unwrap().as_ref() != Some(&url) {
                return;
            }
            let Some(ui) = app.ui.upgrade() else { return };
            let p = ui.global::<Player>();
            if let Some((r, g, b)) = image.to_rgba8().and_then(|pixels| cover_color(pixels.as_bytes())) {
                p.set_big_color(Color::from_rgb_u8(r, g, b));
            }
            p.set_big_cover(rounded(image, 0.03));
            p.set_has_big_cover(true);
            app.force_full_repaint();
        });
    }
}
