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

Freunde und „Zusammen hören“ laufen in den Tests gegen nachgestellte Server. Gegen die Firebase-Emulatoren mit den Regeln
aus `../firebase`: `WAVELY_TEST_FIRESTORE=http://127.0.0.1:8189/v1` und `WAVELY_TEST_RTDB=http://127.0.0.1:9189` setzen.
Der Debug-Bau kann dieselben Emulatoren ohne Konto benutzen (`TestServerReceiver`), `PhoneTest` ist dazu die Gegenstelle.
Die Abläufe gemeinsamer Playlists laufen auch gegen den Firestore-Emulator mit den echten Regeln aus
`../firebase/firestore.rules`. Dazu den Emulator starten (`java -jar cloud-firestore-emulator-….jar --host
127.0.0.1 --port 8095`, von den Firebase-Werkzeugen heruntergeladen nach `~/.cache/firebase/emulators`) und
`WAVELY_FIRESTORE_EMULATOR=127.0.0.1:8095` setzen; ohne wird `SharedRulesTest` übersprungen.

Der Release-Bau ist nicht signiert (mit `-PtestKey` mit dem Testschlüssel dieses Rechners, zum Ausprobieren auf dem Handy): Einen Signaturschlüssel gibt es noch nicht, und er gehört nicht ins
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
| `core/` | `Feature` (Anmeldepunkte), `Messages` (kurze Meldungen), `Problem` (Fehler → verständlicher Satz), `ErrorLog` (Fehlerberichte), Http, Json |
| `core/model/` | `Track` – dasselbe JSON wie `native/src/player.rs` |
| `core/store/` | JSON-Dateien im App-Ordner, Einstellungen (Schlüssel wie `native/src/store.rs`), Verlauf |
| `core/ui/` | Farben, Symbole, gemeinsame Bausteine, `rememberLoad`/`LoadContent` für ladende Seiten |
| `navigation/` | Rahmen mit unterer Leiste, `Nav` (wohin es geht), Song-Menü |
| `player/` | `PlayQueue` (reine Logik), `PlayerController` (einziger Zugang zu ExoPlayer), `PlaybackService`, Datenquelle, `Leveler` (Lautstärke angleichen), `SleepTimer` |
| `player/ui/` | Mini-Player, große Ansicht, Warteschlange |
| `feature/playlists/` | Wavely-Playlists: `Playlists` (reine Logik), `PlaylistStore`, `PlaylistSync`, doppelte Songs, Sortierung |
| `feature/sharedplaylists/` | gemeinsame Playlists: `SharedCloud` (Dokumente), `SharedLists` (Abgleich, Aktionen), `FriendLink` (Anschluss an die Freunde) |
| `feature/offline/` | Offline-Songs: `Offline` (Verzeichnis, Dateien), `Downloader`, `OfflineWorker` (WorkManager), Cover ohne Internet |
| `youtube/` | InnerTube-Anfragen, Auswertung, Anmeldung, Stream-Adressen (`YtStreams`; Premium und ab 18: `YtPlayer`), Likes, eigene Playlists |
| `account/` | Wavely-Konto, `Firestore` (lesen, abfragen, `commit`), `Reports` (Feedback und Fehlerberichte) |
| `feature/home/` | Startseite: Weiterhören, Tagesmixe, Stimmungen, Neuerscheinungen, automatische Playlists |
| `feature/lyrics/` | Songtexte von LRCLIB und YouTube Music |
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
| Hinweis über dem Mini-Player | `banner` |
| eigene Datei statt Stream | `localFile` |
| beim Start loslegen | `start(graph)` |

Was Funktionen voneinander wissen müssen, verbindet `connectFeatures` in `Features.kt` (z. B. Freunde → Punkte,
Rückblick → Playlists). Zum Mitbenutzen:

| Baustein | Wofür |
| --- | --- |
| `graph.plays` | gehörte Songs (`stats/plays.jsonl`); `heard` meldet jeden neuen |
| `graph.playlists` | Wavely-Playlists |
| `PointsFeature.points` | Punkte und Wochen-Challenges |
| `FriendsFeature.service` | Freundesliste, Posteingang, `send`; Freund auswählen mit `FriendsFeature.pickFriend` |
| `TogetherFeature.service` | `withOthers()` (gerade mit anderen im Raum), `room` |

Daten in der Cloud: Format in `../docs/geraete-abgleich.md`. „Zusammen hören“ (`Protocol.kt`) muss genau zum PC
passen: Der Gastgeber meldet seinen Stand, Mitglieder (`GuestRoom`) folgen ihm und schalten nie selbst weiter.

### Gleiche Regeln wie am PC

Punkte, Challenges, IDs in der Cloud und Rückblick-Zahlen müssen genau zum Windows-Code passen. Die
Vergleichswerte in `app/src/test/resources/reference.json` erzeugt der echte Rust-Code. Nach Änderungen an
`points.rs`, `challenges.rs`, `dedupe.rs` oder `story_stats.rs` in `app/src/test/reference` neu erzeugen:
`cargo run --offline > ../resources/reference.json`.

### Regeln

- `PlayerController` nur im UI-Thread benutzen, ExoPlayer nie direkt.
- Fehler über `Problem.diagnose` in einen Satz verwandeln; die technische Meldung gehört nur ins Protokoll.
- Cookies, Tokens und Passwörter nie protokollieren. Der App-Ordner ist vom Backup ausgenommen.
- Entwicklungsversionen und Tests schreiben nie in die echte Datenbank: `Firestore` und `Rtdb` verweigern das
  selbst. Vor allem anderen, was etwas verschickt, `graph.checkCloudWrites()` aufrufen; Tests laufen gegen `MockWebServer`.
- Fehlerberichte enthalten nichts Persönliches (`ErrorLog.clean`); in Meldungen keine Songtitel oder Namen schreiben.
- Wer eine Liste abspielt, gibt einen `PlayContext` mit, sonst fehlt sie unter „Weiterhören“.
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

- Keine Nachrichten von Freunden, solange die App zu ist (dafür bräuchte es Push-Nachrichten).
- „Zusammen hören“: Ist lange Pause und der Bildschirm aus, schläft das Handy ein und verbindet sich erst beim Öffnen neu.
- Premium-Qualität, Songs „ab 18“ und der YouTube-Verlauf sind ohne echtes Konto gebaut und noch nicht damit ausprobiert.
- YouTube ändert sein Player-Skript öfter; dann kann `PlayerScript` die Adressen für Premium und „ab 18“ nicht mehr
  entschlüsseln. Normale Songs laufen weiter über NewPipeExtractor.
