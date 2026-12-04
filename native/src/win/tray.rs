//! Symbol im Infobereich der Taskleiste (neben der Uhr).
//!
//! Linksklick holt das Fenster nach vorn, Rechtsklick öffnet ein Menü (Abspielen/Pause, Weiter,
//! Zurück, Mini-Player, Öffnen, Beenden). Der Tooltip zeigt den aktuellen Song.
//! Die Nachrichten kommen an einem eigenen unsichtbaren Fenster an; Aktionen gehen wie bei den
//! Taskleisten-Buttons an `super::action` („toggle“, „next“, „previous“, „mini“, „show“, „quit“).
//! Alles läuft im UI-Thread.

use std::{cell::RefCell, mem::size_of};

use windows::{
    core::{w, PCWSTR},
    Win32::{
        Foundation::{HWND, LPARAM, LRESULT, POINT, WPARAM},
        System::LibraryLoader::GetModuleHandleW,
        UI::{
            Shell::{
                ExtractIconExW, Shell_NotifyIconW, NIF_ICON, NIF_INFO, NIF_MESSAGE, NIF_SHOWTIP, NIF_TIP, NIIF_NONE,
                NIM_ADD, NIM_DELETE, NIM_MODIFY, NIM_SETVERSION, NIN_SELECT, NOTIFYICONDATAW,
                NOTIFYICON_VERSION_4,
            },
            WindowsAndMessaging::{
                AppendMenuW, CreatePopupMenu, CreateWindowExW, DefWindowProcW, DestroyMenu, GetCursorPos,
                PostMessageW, RegisterClassExW, RegisterWindowMessageW, SetForegroundWindow, SetMenuDefaultItem,
                TrackPopupMenu, HICON, MF_GRAYED, MF_SEPARATOR, MF_STRING, TPM_BOTTOMALIGN, TPM_RETURNCMD,
                TPM_RIGHTBUTTON, WINDOW_EX_STYLE, WM_APP, WM_CONTEXTMENU, WM_LBUTTONDBLCLK, WM_NULL, WNDCLASSEXW,
                WS_POPUP,
            },
        },
    },
};

const CALLBACK_MSG: u32 = WM_APP + 41;
/// Auswahl per Tastatur (NIN_SELECT | NINF_KEY), fehlt im windows-Crate
const NIN_KEYSELECT: u32 = NIN_SELECT | 0x1;
const ICON_ID: u32 = 1;

const CMD_TOGGLE: usize = 1;
const CMD_NEXT: usize = 2;
const CMD_PREVIOUS: usize = 3;
const CMD_MINI: usize = 4;
const CMD_SHOW: usize = 5;
const CMD_QUIT: usize = 6;

struct Tray {
    hwnd: HWND,
    icon: HICON,
    has_track: bool,
    playing: bool,
    tip: String,
}

thread_local! {
    static TRAY: RefCell<Option<Tray>> = const { RefCell::new(None) };
    /// „TaskbarCreated“: Explorer wurde neu gestartet, Symbol neu anmelden
    static CREATED_MSG: std::cell::Cell<u32> = const { std::cell::Cell::new(0) };
}

/// Symbol anlegen; muss im UI-Thread laufen.
pub fn init() {
    if TRAY.with(|t| t.borrow().is_some()) {
        return;
    }
    let Some(hwnd) = (unsafe { create_window() }) else {
        eprintln!("Infobereich: kein Fenster");
        return;
    };
    let icon = unsafe { load_icon() };
    TRAY.with(|t| {
        *t.borrow_mut() = Some(Tray { hwnd, icon, has_track: false, playing: false, tip: "Wavely".into() });
    });
    add();
}

/// Symbol entfernen (beim Beenden)
pub fn remove() {
    TRAY.with(|t| {
        if let Some(tray) = t.borrow_mut().take() {
            let data = base_data(tray.hwnd);
            unsafe {
                let _ = Shell_NotifyIconW(NIM_DELETE, &data);
            }
        }
    });
}

/// Aktuellen Song für Tooltip und Menü übernehmen (im UI-Thread)
pub fn update(has_track: bool, playing: bool, title: &str, artist: &str) {
    let tip = tooltip(has_track, playing, title, artist);
    TRAY.with(|t| {
        let mut t = t.borrow_mut();
        let Some(tray) = t.as_mut() else { return };
        tray.has_track = has_track;
        tray.playing = playing;
        if tray.tip != tip {
            tray.tip = tip;
            let mut data = base_data(tray.hwnd);
            data.uFlags = NIF_TIP | NIF_SHOWTIP;
            copy_wide(&mut data.szTip, &tray.tip);
            unsafe {
                let _ = Shell_NotifyIconW(NIM_MODIFY, &data);
            }
        }
    });
}

/// Kurzer Hinweis am Symbol (z. B. „Wavely läuft im Hintergrund weiter“)
pub fn notify(title: &str, text: &str) {
    TRAY.with(|t| {
        let t = t.borrow();
        let Some(tray) = t.as_ref() else { return };
        let mut data = base_data(tray.hwnd);
        data.uFlags = NIF_INFO;
        data.dwInfoFlags = NIIF_NONE;
        copy_wide(&mut data.szInfoTitle, title);
        copy_wide(&mut data.szInfo, text);
        unsafe {
            let _ = Shell_NotifyIconW(NIM_MODIFY, &data);
        }
    });
}

/// Text des Tooltips: Titel und Künstler (Windows erlaubt höchstens 127 Zeichen)
fn tooltip(has_track: bool, playing: bool, title: &str, artist: &str) -> String {
    if !has_track || title.is_empty() {
        return "Wavely".into();
    }
    let mut lines = vec![title.to_string()];
    if !artist.is_empty() {
        lines.push(artist.to_string());
    }
    lines.push(if playing { "Wavely".into() } else { "Wavely (pausiert)".into() });
    lines.join("\n")
}

fn base_data(hwnd: HWND) -> NOTIFYICONDATAW {
    NOTIFYICONDATAW { cbSize: size_of::<NOTIFYICONDATAW>() as u32, hWnd: hwnd, uID: ICON_ID, ..Default::default() }
}

/// Kopiert Text in ein festes UTF-16-Feld (kürzt, immer mit Null am Ende)
fn copy_wide<const N: usize>(field: &mut [u16; N], text: &str) {
    let mut units: Vec<u16> = text.encode_utf16().take(N - 1).collect();
    // Keine halben Ersatzpaare am Ende (Emoji in Titeln)
    if units.last().is_some_and(|u| (0xD800..0xDC00).contains(u)) {
        units.pop();
    }
    field.fill(0);
    field[..units.len()].copy_from_slice(&units);
}

fn add() {
    TRAY.with(|t| {
        let t = t.borrow();
        let Some(tray) = t.as_ref() else { return };
        let mut data = base_data(tray.hwnd);
        data.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP | NIF_SHOWTIP;
        data.uCallbackMessage = CALLBACK_MSG;
        data.hIcon = tray.icon;
        copy_wide(&mut data.szTip, &tray.tip);
        unsafe {
            // Nach einem Explorer-Neustart kann das alte Symbol noch angemeldet sein
            let _ = Shell_NotifyIconW(NIM_DELETE, &data);
            if Shell_NotifyIconW(NIM_ADD, &data).as_bool() {
                data.Anonymous.uVersion = NOTIFYICON_VERSION_4;
                let _ = Shell_NotifyIconW(NIM_SETVERSION, &data);
            }
        }
    });
}

unsafe fn create_window() -> Option<HWND> {
    let instance = unsafe { GetModuleHandleW(None) }.ok()?;
    let class_name: PCWSTR = w!("WavelyTray");
    let class = WNDCLASSEXW {
        cbSize: size_of::<WNDCLASSEXW>() as u32,
        lpfnWndProc: Some(window_proc),
        hInstance: instance.into(),
        lpszClassName: class_name,
        ..Default::default()
    };
    unsafe {
        RegisterClassExW(&class);
        CREATED_MSG.with(|c| c.set(RegisterWindowMessageW(w!("TaskbarCreated"))));
        // Unsichtbares normales Fenster (kein HWND_MESSAGE: das bekäme „TaskbarCreated“ nicht)
        CreateWindowExW(
            WINDOW_EX_STYLE(0),
            class_name,
            w!("Wavely Infobereich"),
            WS_POPUP,
            0,
            0,
            0,
            0,
            None,
            None,
            Some(instance.into()),
            None,
        )
        .ok()
    }
}

/// Kleines Symbol aus der exe (hat eigene Fassungen für kleine Größen)
unsafe fn load_icon() -> HICON {
    let Ok(exe) = std::env::current_exe() else { return HICON::default() };
    let path: Vec<u16> = exe.as_os_str().to_string_lossy().encode_utf16().chain(std::iter::once(0)).collect();
    let mut small = HICON::default();
    unsafe { ExtractIconExW(PCWSTR(path.as_ptr()), 0, None, Some(&mut small), 1) };
    small
}

unsafe extern "system" fn window_proc(hwnd: HWND, msg: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
    if msg == CALLBACK_MSG {
        // NOTIFYICON_VERSION_4: Ereignis im unteren Wort von lparam
        match (lparam.0 & 0xffff) as u32 {
            NIN_SELECT | NIN_KEYSELECT | WM_LBUTTONDBLCLK => super::action("show"),
            WM_CONTEXTMENU => unsafe { show_menu(hwnd) },
            _ => {}
        }
        return LRESULT(0);
    }
    let created = CREATED_MSG.with(|c| c.get());
    if created != 0 && msg == created {
        add();
        return LRESULT(0);
    }
    unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
}

unsafe fn show_menu(hwnd: HWND) {
    let (has_track, playing) = TRAY.with(|t| t.borrow().as_ref().map(|t| (t.has_track, t.playing))).unwrap_or_default();
    let Ok(menu) = (unsafe { CreatePopupMenu() }) else { return };
    let track_flags = if has_track { MF_STRING } else { MF_STRING | MF_GRAYED };
    unsafe {
        let _ = AppendMenuW(menu, track_flags, CMD_TOGGLE, if playing { w!("Pause") } else { w!("Abspielen") });
        let _ = AppendMenuW(menu, track_flags, CMD_NEXT, w!("Weiter"));
        let _ = AppendMenuW(menu, track_flags, CMD_PREVIOUS, w!("Zurück"));
        let _ = AppendMenuW(menu, MF_SEPARATOR, 0, PCWSTR::null());
        let _ = AppendMenuW(menu, MF_STRING, CMD_MINI, w!("Mini-Player"));
        let _ = AppendMenuW(menu, MF_STRING, CMD_SHOW, w!("Wavely öffnen"));
        let _ = SetMenuDefaultItem(menu, CMD_SHOW as u32, 0);
        let _ = AppendMenuW(menu, MF_SEPARATOR, 0, PCWSTR::null());
        let _ = AppendMenuW(menu, MF_STRING, CMD_QUIT, w!("Beenden"));

        let mut point = POINT::default();
        let _ = GetCursorPos(&mut point);
        // Ohne Vordergrund schließt das Menü nicht, wenn man daneben klickt
        let _ = SetForegroundWindow(hwnd);
        let picked = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON | TPM_BOTTOMALIGN, point.x, point.y, None, hwnd, None);
        let _ = PostMessageW(Some(hwnd), WM_NULL, WPARAM(0), LPARAM(0));
        let _ = DestroyMenu(menu);
        let action = match picked.0 as usize {
            CMD_TOGGLE => "toggle",
            CMD_NEXT => "next",
            CMD_PREVIOUS => "previous",
            CMD_MINI => "mini",
            CMD_SHOW => "show",
            CMD_QUIT => "quit",
            _ => return,
        };
        super::action(action);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tooltip_shows_song() {
        assert_eq!(tooltip(false, false, "", ""), "Wavely");
        assert_eq!(tooltip(true, true, "Titel", "Künstler"), "Titel\nKünstler\nWavely");
        assert_eq!(tooltip(true, false, "Titel", ""), "Titel\nWavely (pausiert)");
    }

    #[test]
    fn copy_wide_truncates() {
        let mut field = [1u16; 8];
        copy_wide(&mut field, "abcdefghij");
        assert_eq!(&field[..7], "abcdefg".encode_utf16().collect::<Vec<_>>().as_slice());
        assert_eq!(field[7], 0);
        // Emoji (Ersatzpaar) wird nicht halbiert
        let mut field = [1u16; 3];
        copy_wide(&mut field, "a😀");
        assert_eq!(field, [b'a' as u16, 0, 0]);
    }
}
