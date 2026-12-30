# Wavely für Android

Kotlin, Jetpack Compose, Media3. Musik kommt von YouTube Music (und später von heruntergeladenen
Songs); Songs von Spotify und SoundCloud laufen über den passenden YouTube-Song. Vorbild für Verhalten
und Datenformate ist die Windows-App in `../native/`.

## Bauen und testen

Voraussetzungen: JDK 21, Android-SDK mit Platform 36 und Build-Tools 36.0.0. Der Pfad zum SDK steht in
`local.properties` (`sdk.dir=…`, wird nicht eingecheckt) oder in `ANDROID_HOME`. Fehlende SDK-Teile lädt
der Bau absichtlich nicht nach (`android.builder.sdkDownload=false`).

```
gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
gradlew testDebugUnitTest             # ohne Internet
gradlew testDebugUnitTest -Plive      # zusätzlich gegen das echte YouTube Music, ohne Anmeldung
gradlew lintDebug
gradlew assembleRelease               # verkleinert, noch nicht signiert
gradlew installDebug
```

Die Abläufe gemeinsamer Playlists laufen auch gegen den Firestore-Emulator mit den echten Regeln aus
`../firebase/firestore.rules`. Dazu den Emulator starten (`java -jar cloud-firestore-emulator-….jar --host
127.0.0.1 --port 8095`, von den Firebase-Werkzeugen heruntergeladen nach `~/.cache/firebase/emulators`) und
`WAVELY_FIRESTORE_EMULATOR=127.0.0.1:8095` setzen; ohne wird `SharedRulesTest` übersprungen.

Der Release-Bau ist nicht signiert: Einen Signaturschlüssel gibt es noch nicht, und er gehört nicht ins
Repo (`*.jks`, `*.keystore` und `keystore.properties` sind ausgeschlossen). Wer R8-Regeln oder
Bibliotheken ändert, muss den Release-Bau auch einmal starten – was R8 wegwirft, fällt erst dann auf.

**Versionen:** `compileSdk` ist 36. Neuere Fassungen von androidx core, navigation, lifecycle, Compose,
OkHttp und Coil verlangen 37; deshalb stehen in `gradle/libs.versions.toml` die letzten, die mit 36 gehen.
Kotlin ist neuer als das im Android-Plugin eingebaute, weil NewPipeExtractor es braucht.

## Aufbau

Alles unter `app/src/main/java/app/wavely/android/`:

| Paket | Inhalt |
| --- | --- |
| `AppGraph.kt` | gemeinsame Bausteine, einmal je Prozess (`context.graph`) |
| `Features.kt` | Liste aller Funktionen |
| `core/` | `Feature` (Anmeldepunkte), `Messages` (kurze Meldungen), `Problem` (Fehler → verständlicher Satz), Http, Json |
| `core/model/` | `Track` – dasselbe JSON wie `native/src/player.rs` |
| `core/store/` | JSON-Dateien im App-Ordner, Einstellungen (Schlüssel wie `native/src/store.rs`), Verlauf |
| `core/ui/` | Farben, Symbole, gemeinsame Bausteine, `rememberLoad`/`LoadContent` für ladende Seiten |
| `navigation/` | Rahmen mit unterer Leiste, `Nav` (wohin es geht), Song-Menü |
| `player/` | `PlayQueue` (reine Logik), `PlayerController` (einziger Zugang zu ExoPlayer), `PlaybackService`, Datenquelle |
| `player/ui/` | Mini-Player, große Ansicht, Warteschlange |
| `youtube/` | InnerTube-Anfragen, Auswertung, Anmeldung, Stream-Adressen, Likes, eigene Playlists |
| `account/` | Wavely-Konto und `Firestore` (lesen, abfragen, `commit`) |
| `feature/playlists/` | Wavely-Playlists: `Playlists` (reine Logik), `PlaylistStore`, `PlaylistSync`, doppelte Songs, Sortierung |
| `feature/sharedplaylists/` | gemeinsame Playlists: `SharedCloud` (Dokumente), `SharedLists` (Abgleich, Aktionen), `FriendLink` (Anschluss an die Freunde) |
| `feature/offline/` | Offline-Songs: `Offline` (Verzeichnis, Dateien), `Downloader`, `OfflineWorker` (WorkManager), Cover ohne Internet |
| `feature/…` | je Funktion ein Paket |

Internet, WLAN und „App ist zu sehen“ stehen in `graph.device`; `whileOnline` (in `PlaylistsFeature.kt`)
lässt einen Abgleich regelmäßig und nach Änderungen laufen.

### Eine Funktion ausbauen

Jede Funktion ist ein `object …Feature : Feature` in ihrem Paket und **schon in `Features.kt` eingetragen**.
Sie meldet selbst an, was sie woanders zeigt; fremde Dateien müssen nicht geändert werden, mehrere können
also gleichzeitig entstehen:

| Was | Wie |
| --- | --- |
| eigene Seiten | `screens` (öffnen mit `nav.go("route")`) |
| Zeile im Profil | `profileEntries` |
| Abschnitt auf der Startseite | `homeSection` |
| Eintrag im Song-Menü | `trackActions` |
| Reiter in der großen Player-Ansicht | `playerPanel` |
| eigene Datei statt Stream | `localFile` |
| beim Start loslegen | `start(graph)` |

Noch leer:

| Paket | Vorbild am PC | Anknüpfpunkte |
| --- | --- | --- |
| `feature/lyrics` | `services/lyrics.rs` | `playerPanel`, `graph.player.position` |
| `feature/recap` | `recap.rs` | `PlayerEvent.Finished` → `plays.jsonl` |
| `feature/points` | `points.rs` | `PlayerEvent.Progress`/`Finished`, `account.firestore` |
| `feature/friends` | `friends.rs` | `account.firestore`, `PlayerEvent.Started` |
| `feature/together` | `together.rs` | `player.interceptor`, `player.direct { }`, `player.followsOther` |
| `feature/sync` | `../docs/geraete-abgleich.md` | `settings.changes`/`applyRemote`, `graph.history`, `player.events` |

Hängt eine Funktion von einer anderen ab: gemeinsam hören braucht die Freundesliste, der Rückblick und die
Punkte zählen dieselben gehörten Songs (`plays.jsonl`), der Abgleich überträgt sie.

### Regeln

- `PlayerController` nur im UI-Thread benutzen, ExoPlayer nie direkt.
- Fehler über `Problem.diagnose` in einen Satz verwandeln; die technische Meldung gehört nur ins Protokoll.
- Cookies, Tokens und Passwörter nie protokollieren. Der App-Ordner ist vom Backup ausgenommen.
- Dateien nur über `graph.files`, je Funktion eine eigene.
- Texte auf Deutsch, einfach und ohne Fachbegriffe.

## Entscheidungen

- **JSON-Dateien statt Datenbank:** dieselben Formate wie am PC, das macht den Abgleich einfach; die Mengen sind klein.
- **NewPipeExtractor statt yt-dlp** für die Stream-Adressen (GPL-3 wie Wavely). Nur für die Adressen; Suche
  und Bibliothek laufen über eigene InnerTube-Anfragen wie in `native/src/services/ytm.rs`.
- **Streams in 512-KB-Stücken** mit genau der Browser-Kennung, für die YouTube die Adresse ausgestellt hat
  (`YtStream.userAgent`) – sonst antwortet YouTube mit 403.
- **Keine Bibliothek für Abhängigkeiten** (Hilt o. Ä.): `AppGraph` reicht.

## Bekannte Lücken

- Songs „ab 18“ und Premium-Qualität gehen noch nicht (dafür müsste die Stream-Anfrage angemeldet sein).
- Noch ohne Wirkung und deshalb nicht in den Einstellungen: `normalize`, `hideAiSongs`, `syncYouTubeHistory`, `errorReports`.
- Startseite: Tagesmixe, Stimmungen und Neues von deinen Künstlern fehlen (`native/src/home.rs`).
- Gemeinsame Playlists: Bis die Freunde angeschlossen sind (`SharedPlaylistsFeature.friends`), haben Einladungen keinen Spamschutz.
- Konto: Namen ändern, Konto löschen und das Profildokument (`touch_profile`) fehlen.
