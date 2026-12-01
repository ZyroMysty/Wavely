<p align="center">
  <img src="native/assets/logo.svg" width="96" alt="Wavely-Logo" />
</p>

<h1 align="center">Wavely</h1>

<p align="center">
  Leichtgewichtiger Desktop-Musikplayer für Windows mit eigenem Design –<br />
  lokale Musik, YouTube Music, Spotify und SoundCloud in einer App, mit Discord Rich Presence.
</p>

---

## Funktionen

### Musikquellen
- **Lokale Musik:** Ordner hinzufügen; MP3, FLAC, M4A, OGG, OPUS und WAV werden mit Titel, Künstler, Album und Cover eingelesen.
- **YouTube Music:** Anmeldung mit Google, Playlists, Alben, Lieblingssongs, Suche und Künstlerseiten. Songs liken, Playlists erstellen und Songs hinzufügen. Gehörte Songs landen auf Wunsch im YouTube-Verlauf.
- **Spotify:** Anmeldung, Lieblingssongs, Playlists, Alben, Suche, Künstler und Verlauf.
  - **Premium:** echte Spotify-Wiedergabe direkt in Wavely und Wechsel auf andere Geräte (Spotify Connect).
  - **Free:** Wiedergabe über den passenden Song auf YouTube Music.
- **SoundCloud:** Anmeldung, Likes, Playlists, Alben, gefolgte Künstler, Suche und Künstlerseiten. 30-Sekunden-Ausschnitte (Go+) laufen über YouTube Music in voller Länge.

### Player
- Eigener Player für alle Quellen: Zufall, Wiederholen, Warteschlange und Autoplay mit passenden Songs
- Synchronisierte Liedtexte (LRCLIB, sonst YouTube Music)
- Verlauf für Wavely, YouTube Music, Spotify und SoundCloud
- Offline-Modus: Songs und Playlists herunterladen und ohne Internet hören
- Mini-Player: frei skalierbar, optional immer im Vordergrund

### Windows & Discord
- **Discord Rich Presence:** „Hört …“ mit Titel, Künstler, Cover und Fortschritt
- **Medientasten** und Windows-Medienanzeige mit Cover
- **Taskleisten-Vorschau** mit Zurück, Play/Pause, Weiter und Gefällt mir
- Helles und dunkles Design, frei wählbare Akzentfarbe, einklappbare Seitenleiste

## Installation

Den Installer `Wavely_<version>_x64-setup.exe` von der [Release-Seite](https://github.com/ZyroMysty/Wavely/releases/latest) ausführen. Danach sucht Wavely selbst nach neuen Versionen (signierte Updates über GitHub) und hält das mitgelieferte yt-dlp aktuell.

Was sich in jeder Version geändert hat, steht in den [Release Notes](CHANGELOG.md).

### Spotify Premium

Spotify verlangt seit 2026, dass der Inhaber einer Entwickler-App selbst Premium hat (maximal 5 Nutzer pro App). Für die Premium-Wiedergabe:

1. Auf [developer.spotify.com](https://developer.spotify.com/dashboard) eine App anlegen
   - Redirect URI: `http://127.0.0.1:43827/callback`
   - APIs: **Web API** und **Web Playback SDK**
   - Unter *User Management* die E-Mail-Adresse des Spotify-Kontos eintragen
2. In Wavely unter **Einstellungen → Spotify → Eigene Spotify Client ID** die Client ID eintragen
3. Bei Spotify anmelden

## Selbst bauen

Voraussetzungen: [Rust](https://rustup.rs), [Node.js](https://nodejs.org) (nur für die Build-Skripte) und die Visual Studio Build Tools mit „Desktopentwicklung mit C++“. Für den Installer außerdem NSIS unter `%LOCALAPPDATA%\tauri\NSIS`.

```bash
npm install
```

`npm install` lädt auch yt-dlp (mit Prüfsummen-Kontrolle) nach `native/bin`.

```bash
cd native
cargo run
```

Installer bauen (landet in `native/dist/`):

```bash
npm run build
```

Liegt der Update-Schlüssel unter `~/.tauri/wavely.key`, wird der Installer für automatische Updates signiert. `npm run release` veröffentlicht ihn dann als GitHub-Release, mit den Notizen der Version aus `CHANGELOG.md`.

## Aufbau

Native Windows-App in Rust, Oberfläche mit [Slint](https://slint.dev) (ohne Browser-Technik). Die frühere Tauri-Version liegt im Tag `tauri-final`.

| Pfad | Zweck |
| --- | --- |
| `native/ui/` | Oberfläche (Slint): Ansichten, Wiedergabeleiste, Einstellungen, Dialoge |
| `native/src/main.rs`, `player.rs` | Start, Wiedergabe, Warteschlange, Autoplay |
| `native/src/audio/` | Eigener Audio-Player: Streams, Dekodieren, Lautstärke-Ausgleich, Tempo |
| `native/src/services/ytm.rs` | YouTube Music: Bibliothek, Suche, Künstler, Verlauf |
| `native/src/services/spotify.rs`, `spotify_engine.rs` | Spotify: Anmeldung (PKCE), Web API, Premium-Wiedergabe |
| `native/src/services/soundcloud.rs` | SoundCloud: Bibliothek, Suche, Streams |
| `native/src/services/library.rs`, `local.rs` | Lokale Ordner, Tags und Cover |
| `native/src/offline.rs`, `services/ytdlp.rs` | Downloads und yt-dlp (mit Selbst-Update) |
| `native/src/services/presence.rs`, `lastfm.rs`, `lyrics.rs` | Discord Rich Presence, Last.fm, Liedtexte |
| `native/src/account.rs`, `together.rs` | Wavely-Konto (Abgleich) und Zusammen hören |
| `native/src/win/` | Windows: Medientasten, Taskleisten-Buttons, Mini-Player, Anmeldefenster |
| `native/src/updater.rs` | Signierte Updates über GitHub |
| `native/vendor/rustypipe` | Gepatchte Kopie von RustyPipe (siehe `native/vendor/README.md`) |
| `native/installer/wavely.nsi` | Installer (ersetzt auch die frühere Tauri-Wavely) |

## Lizenz-Hinweis

Wavely nutzt [RustyPipe](https://codeberg.org/ThetaDev/rustypipe) (GPL-3.0). Wird Wavely weitergegeben, muss es daher ebenfalls unter GPL-3.0 stehen und der Quellcode verfügbar sein. yt-dlp steht unter der Unlicense.

Wavely ist ein privates Projekt und steht in keiner Verbindung zu YouTube, Spotify, SoundCloud oder Discord.
