package app.wavely.android.feature.home

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.HistoryEntry
import java.io.File
import kotlinx.serialization.Serializable

/** Zeile der Hörstatistik (`stats/plays.jsonl`, Format wie `stats_flush` in `native/src/main.rs`) */
@Serializable
data class Play(
    /** Beginn (Unix-Millisekunden) */
    val t: Long = 0,
    /** Gehörte Sekunden */
    val s: Long = 0,
    /** Länge des Songs in Sekunden */
    val d: Double = 0.0,
    val src: String = Track.YOUTUBE,
    val id: String = "",
    val title: String = "",
    val artist: String? = null,
    val album: String? = null,
    val art: String? = null,
) {
    /** Wirklich gehört (nicht nur angespielt): mindestens 30 s oder die Hälfte des Songs */
    val heard get() = s >= 30 || (d > 0 && s >= d * 0.5)

    fun track() = Track(source = src, id = id, title = title, artist = artist?.takeIf { it.isNotEmpty() }, album = album, duration = d, artworkUrl = art, path = id.takeIf { src == Track.LOCAL })
}

/** Was die Startseite von der Hörstatistik braucht: alle Einträge, älteste zuerst. Liest eine Datei, nicht im UI-Thread. */
fun interface PlayLog {
    fun plays(): List<Play>
}

/**
 * Liest `plays.jsonl` (die Datei schreibt der Rückblick). Was davor gehört wurde oder solange es sie
 * noch nicht gibt, kommt aus dem Verlauf; dort steht nicht, wie lange – es zählt als ganz gehört.
 */
class PlayFile(private val file: File, private val history: () -> List<HistoryEntry>) : PlayLog {
    override fun plays(): List<Play> {
        val logged = (runCatching { file.readLines() }.getOrNull().orEmpty())
            .mapNotNull { line -> runCatching { AppJson.decodeFromString<Play>(line) }.getOrNull() }
            .sortedBy { it.t }
        val since = logged.firstOrNull()?.t ?: Long.MAX_VALUE
        val before = history().filter { it.playedAt < since }.map { (t, at) ->
            Play(at, t.duration.toLong().coerceAtLeast(30), t.duration, t.source, t.id, t.title, t.artist, t.album, t.artworkUrl)
        }
        return before.sortedBy { it.t } + logged
    }
}
