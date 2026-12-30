# Abgleich zwischen Geräten

Gemeinsames Format für Windows (`native/`) und Android (`android/`). Wer hier etwas ändert, ändert
beide Apps. Alles liegt in Firestore unter `users/{uid}` und ist nur für das eigene Konto lesbar
(`firebase/firestore.rules`, Platzhalter-Regel – keine Änderung nötig).

Schon vorhanden (Vorlage ist der Windows-Code):

| Daten | Ort | Code |
| --- | --- | --- |
| Verlauf und Hörstatistik | `users/{uid}/plays/{key}` | `native/src/account.rs` |
| Wavely-Playlists | `users/{uid}/playlists/{id}` | `native/src/account.rs` |
| Punkte-Buchungen | `users/{uid}/points/{id}` | `native/src/points.rs` |

Neu sind drei Arten von Dokumenten unter `users/{uid}/state/`. Zeiten sind Unix-Millisekunden,
`syncedAt` ist die Serverzeit (`REQUEST_TIME`). `device` ist die Gerätekennung aus der Anmeldung.

## Einstellungen: `state/settings`

- `values`: Map Schlüssel → Wert, Schlüssel wie in `settings.json` (camelCase)
- `changed`: Map Schlüssel → Zeitpunkt der letzten Änderung
- `device`, `syncedAt`

Je Schlüssel gewinnt die neueste Änderung. Geschrieben werden nur geänderte Schlüssel
(`updateMask` mit `values.<key>` und `changed.<key>`), nie das ganze Dokument. Beim ersten Abgleich
eines Geräts gewinnt der Stand in der Cloud; dort fehlende Schlüssel lädt das Gerät hoch.

Abgeglichen werden: `theme`, `accent`, `startView`, `autoplay`, `syncYouTubeHistory`, `playbackRate`,
`preservePitch`, `normalize`, `hideAiSongs`, `smartShuffle`, `detectDuplicates`, `mergeDuplicates`,
`homeContinue`, `homeMixes`, `homeReleases`, `homeAuto`, `homeMoods`, `friendsShare`,
`friendsInvisible`, `modules`, `listSort`.

Je Gerät bleiben: Lautstärke, Ausgabegerät, Equalizer (andere Lautsprecher), Streaming- und
Download-Qualität (mobile Daten), Fenster, Mini-Player, Tastenkürzel, Discord, Last.fm,
Fehlerberichte, Update-Kanal.

Kennt eine App einen Wert nicht (z. B. eine Ansicht oder einen Dienst, den es dort nicht gibt),
zeigt sie ihren Standard und lässt den gespeicherten Wert stehen. Bei `modules` und `listSort`
bleiben unbekannte Einträge erhalten.

## Weiterhören: `state/resume`

Der zuletzt gehörte Song des Kontos, egal auf welchem Gerät (ein Dokument, letzter Stand gewinnt).

- `device`, `deviceName` (z. B. „PC“, „Pixel 8“), `platform`: `windows` | `android`
- `track`: Song im Format von `Track` (`native/src/player.rs`)
- `position` (Sekunden), `playing`
- `queue`: Liste der Songs als JSON-Text, höchstens 100 rund um den laufenden; `index` darin
- `shuffle`, `repeat`, `updatedAt`, `syncedAt`

Geschrieben wird nur, wenn auf dem Gerät wirklich Musik lief: bei Songwechsel, Pause, Beenden und
während der Wiedergabe jede Minute. Ein nur wiederhergestellter Stand wird nicht hochgeladen.
Songs mit `source: "local"` kommen nicht in die Warteschlange (Dateien gibt es nur auf dem Gerät);
ist der laufende Song lokal, wird nichts geschrieben. Im Unsichtbar-Modus wird trotzdem
geschrieben, das Dokument sieht nur das eigene Konto.

Gefragt wird beim Öffnen der App und wenn sie wieder in den Vordergrund kommt, wenn

- das Dokument von einem anderen Gerät stammt,
- `syncedAt` neuer ist als der letzte eigene geschriebene Stand und höchstens 14 Tage alt,
- hier gerade nichts spielt und zu diesem `syncedAt` noch nicht gefragt wurde.

Text: „Am PC gehört: Not Afraid · 3:08“ mit „Weiterhören“. Erst beim Antippen werden Warteschlange
und Stelle übernommen und die Wiedergabe beginnt. Sonst bleibt alles, wie es ist.

## Wochen-Challenges: `state/challenges-{weekKey}`

- `weekKey`, `chosen` (Vorlagen-IDs)
- `progress`: Map Art → Liste gezählter Schlüssel (wie `Week` in `native/src/challenges.rs`)

`chosen` legt das erste Gerät der Woche fest (Anlegen nur, wenn das Dokument fehlt), die anderen
übernehmen es. Fortschritt wird nur ergänzt (`appendMissingElements`) und vereinigt. Die
Bonusbuchung hat auf allen Geräten dieselbe ID und zählt deshalb nur einmal.
