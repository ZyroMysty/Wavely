//! Windows-Mediensteuerung („System Media Transport Controls“): Medientasten der Tastatur,
//! das Lautstärke-Overlay von Windows und die Medienkachel in den Schnelleinstellungen.
//!
//! Tastendrücke gehen wie die Taskleisten-Buttons an `super::action`.

use std::cell::RefCell;

use windows::{
    core::{factory, HSTRING},
    Foundation::{TypedEventHandler, Uri},
    Media::{
        MediaPlaybackStatus, MediaPlaybackType, SystemMediaTransportControls, SystemMediaTransportControlsButton,
        SystemMediaTransportControlsButtonPressedEventArgs,
    },
    Storage::Streams::{DataWriter, InMemoryRandomAccessStream, RandomAccessStreamReference},
    Win32::{Foundation::HWND, System::WinRT::ISystemMediaTransportControlsInterop},
};

/// Was Windows anzeigen soll (kommt aus der Oberfläche)
#[derive(Clone, Default, PartialEq)]
pub struct MediaInfo {
    pub has_track: bool,
    pub playing: bool,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    /// Bild-Adresse des Songs: http(s) lädt Windows selbst; alles andere (lokale Cover) kommt
    /// als Bilddaten über `set_cover` nach
    pub artwork_url: Option<String>,
}

/// Adresse, die Windows selbst laden kann
pub fn is_web_url(url: &str) -> bool {
    url.starts_with("https://") || url.starts_with("http://")
}

struct Media {
    controls: SystemMediaTransportControls,
    info: MediaInfo,
}

thread_local! {
    static MEDIA: RefCell<Option<Media>> = const { RefCell::new(None) };
}

/// Einrichten; muss im UI-Thread laufen.
pub fn init(hwnd: HWND) {
    let controls = (|| -> windows::core::Result<SystemMediaTransportControls> {
        let interop = factory::<SystemMediaTransportControls, ISystemMediaTransportControlsInterop>()?;
        let controls: SystemMediaTransportControls = unsafe { interop.GetForWindow(hwnd)? };
        controls.SetIsEnabled(true)?;
        controls.SetIsPlayEnabled(true)?;
        controls.SetIsPauseEnabled(true)?;
        controls.SetIsNextEnabled(true)?;
        controls.SetIsPreviousEnabled(true)?;
        controls.SetPlaybackStatus(MediaPlaybackStatus::Closed)?;

        controls.ButtonPressed(&TypedEventHandler::<
            SystemMediaTransportControls,
            SystemMediaTransportControlsButtonPressedEventArgs,
        >::new(move |_, args| {
            // Play und Pause getrennt melden, damit „Pause“ nie versehentlich startet
            let action = match args.ok()?.Button()? {
                SystemMediaTransportControlsButton::Play => "play",
                SystemMediaTransportControlsButton::Pause | SystemMediaTransportControlsButton::Stop => "pause",
                SystemMediaTransportControlsButton::Next => "next",
                SystemMediaTransportControlsButton::Previous => "previous",
                _ => return Ok(()),
            };
            super::action(action);
            Ok(())
        }))?;
        Ok(controls)
    })();
    if let Ok(controls) = controls {
        MEDIA.with(|m| {
            *m.borrow_mut() = Some(Media {
                controls,
                info: MediaInfo::default(),
            })
        });
    }
}

/// Neuen Stand an Windows melden (im UI-Thread). Gibt die Cover-Adresse zurück, deren Bilddaten
/// jetzt über `set_cover` nachgereicht werden sollen (neues lokales Cover), sonst `None`.
pub fn update(info: MediaInfo) -> Option<String> {
    MEDIA.with(|m| {
        let mut m = m.borrow_mut();
        let media = m.as_mut()?;
        if media.info == info {
            return None;
        }
        let metadata_changed = media.info.title != info.title
            || media.info.artist != info.artist
            || media.info.album != info.album
            || media.info.artwork_url != info.artwork_url
            || media.info.has_track != info.has_track;
        let _ = apply(&media.controls, &info, metadata_changed);
        let wanted = (metadata_changed && info.has_track)
            .then(|| info.artwork_url.clone())
            .flatten()
            .filter(|url| !is_web_url(url));
        media.info = info;
        wanted
    })
}

fn apply(controls: &SystemMediaTransportControls, info: &MediaInfo, metadata_changed: bool) -> windows::core::Result<()> {
    controls.SetPlaybackStatus(match (info.has_track, info.playing) {
        (false, _) => MediaPlaybackStatus::Closed,
        (true, true) => MediaPlaybackStatus::Playing,
        (true, false) => MediaPlaybackStatus::Paused,
    })?;
    if !metadata_changed {
        return Ok(());
    }
    let updater = controls.DisplayUpdater()?;
    if !info.has_track {
        updater.ClearAll()?;
        return updater.Update();
    }
    updater.SetType(MediaPlaybackType::Music)?;
    let music = updater.MusicProperties()?;
    music.SetTitle(&HSTRING::from(info.title.as_deref().unwrap_or("")))?;
    music.SetArtist(&HSTRING::from(info.artist.as_deref().unwrap_or("")))?;
    music.SetAlbumTitle(&HSTRING::from(info.album.as_deref().unwrap_or("")))?;
    // Lokale Cover: erst ohne Bild melden, die Bilddaten kommen über `set_cover`
    let thumbnail = info
        .artwork_url
        .as_deref()
        .filter(|url| is_web_url(url))
        .and_then(|url| Uri::CreateUri(&HSTRING::from(url)).ok())
        .and_then(|uri| RandomAccessStreamReference::CreateFromUri(&uri).ok());
    updater.SetThumbnail(thumbnail.as_ref())?;
    updater.Update()
}

/// Bilddaten (PNG/JPEG) für ein Cover, das Windows nicht selbst laden kann (lokale Dateien).
/// Wird nur übernommen, wenn `url` noch das Cover des aktuellen Songs ist (im UI-Thread).
pub fn set_cover(url: &str, bytes: &[u8]) {
    MEDIA.with(|m| {
        let m = m.borrow();
        let Some(media) = m.as_ref() else { return };
        if !media.info.has_track || media.info.artwork_url.as_deref() != Some(url) {
            return;
        }
        let result = (|| -> windows::core::Result<()> {
            let stream = InMemoryRandomAccessStream::new()?;
            let writer = DataWriter::CreateDataWriter(&stream)?;
            writer.WriteBytes(bytes)?;
            writer.StoreAsync()?.join()?;
            writer.FlushAsync()?.join()?;
            // Strom gehört danach allein dem Bild (sonst schließt der Writer ihn beim Aufräumen)
            writer.DetachStream()?;
            stream.Seek(0)?;
            let updater = media.controls.DisplayUpdater()?;
            updater.SetThumbnail(&RandomAccessStreamReference::CreateFromStream(&stream)?)?;
            updater.Update()
        })();
        if let Err(e) = result {
            eprintln!("Mediensteuerung: Cover nicht übernommen: {e}");
        }
    });
}
