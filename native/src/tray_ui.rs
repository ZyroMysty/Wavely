//! Hintergrundbetrieb: Fenster schließen = im Infobereich weiterlaufen, Fenster zurückholen,
//! Cover lokaler Songs für die Windows-Mediensteuerung (Sperrbildschirm).

use std::sync::Arc;

use slint::ComponentHandle;

use crate::{win, App};

/// Größe des Covers für Windows (Sperrbildschirm, Medienkachel)
const MEDIA_COVER_SIZE: u32 = 300;

impl App {
    /// Fenster schließen: im Infobereich weiterlaufen oder (Einstellung aus) beenden
    pub fn close_requested(self: &Arc<Self>) -> slint::CloseRequestResponse {
        let (to_tray, hint_shown) = {
            let s = self.settings.lock().unwrap();
            (s.close_to_tray, s.close_hint_shown)
        };
        if !to_tray {
            // Wirklich beenden, auch wenn noch ein anderes Fenster (Mini-Player) offen ist
            let _ = slint::quit_event_loop();
            return slint::CloseRequestResponse::HideWindow;
        }
        if let Some(ui) = self.ui.upgrade() {
            win::hide_main(ui.window());
        }
        if !hint_shown {
            win::tray::notify(
                "Wavely läuft im Hintergrund weiter",
                "Zurückholen mit Klick auf das Symbol neben der Uhr. Beenden: Rechtsklick → Beenden.",
            );
            self.settings.lock().unwrap().close_hint_shown = true;
            self.save_settings();
        }
        slint::CloseRequestResponse::KeepWindowShown
    }

    /// Hauptfenster zeigen und nach vorn holen (Infobereich, zweiter Start)
    pub fn bring_to_front(self: &Arc<Self>) {
        let Some(ui) = self.ui.upgrade() else { return };
        win::show_main(ui.window());
        // Inhalt, den Windows beim Verstecken verworfen hat, neu zeichnen
        self.force_full_repaint();
    }

    /// Beim automatischen Start: nur im Infobereich (sonst minimiert in der Taskleiste)
    pub fn start_in_background(self: &Arc<Self>) {
        let Some(ui) = self.ui.upgrade() else { return };
        if self.settings.lock().unwrap().close_to_tray {
            win::hide_main(ui.window());
        } else {
            ui.window().set_minimized(true);
        }
    }

    /// Wavely wirklich beenden (Infobereich-Menü)
    pub fn quit(self: &Arc<Self>) {
        let _ = slint::quit_event_loop();
    }

    /// Cover eines lokalen Songs laden, verkleinern und an die Windows-Mediensteuerung geben
    pub fn load_media_cover(self: &Arc<Self>, url: String) {
        let app = self.clone();
        self.rt.spawn(async move {
            let Some(bytes) = app.covers.raw(&url).await else { return };
            let png = tokio::task::spawn_blocking(move || media_cover_png(&bytes)).await.ok().flatten();
            let Some(png) = png else { return };
            let _ = slint::invoke_from_event_loop(move || win::media::set_cover(&url, &png));
        });
    }
}

/// Bild quadratisch verkleinern und als PNG kodieren (eingebettete Cover sind oft mehrere MB groß)
fn media_cover_png(bytes: &[u8]) -> Option<Vec<u8>> {
    let image = image::load_from_memory(bytes).ok()?;
    let square = image.resize_to_fill(MEDIA_COVER_SIZE, MEDIA_COVER_SIZE, image::imageops::FilterType::Triangle);
    let mut out = std::io::Cursor::new(Vec::new());
    square.to_rgb8().write_to(&mut out, image::ImageFormat::Png).ok()?;
    Some(out.into_inner())
}

#[cfg(test)]
mod tests {
    #[test]
    fn media_cover_is_small_png() {
        let big = image::RgbImage::from_pixel(1200, 800, image::Rgb([200, 30, 90]));
        let mut jpeg = std::io::Cursor::new(Vec::new());
        image::DynamicImage::ImageRgb8(big).write_to(&mut jpeg, image::ImageFormat::Jpeg).unwrap();
        let png = super::media_cover_png(jpeg.get_ref()).unwrap();
        let back = image::load_from_memory(&png).unwrap();
        assert_eq!((back.width(), back.height()), (300, 300));
        assert!(png.starts_with(b"\x89PNG"));
    }
}
