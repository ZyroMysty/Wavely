package app.wavely.android.feature.home

import app.wavely.android.core.store.HistoryEntry
import app.wavely.android.core.store.Play

/** Wirklich gehört (nicht nur angespielt): mindestens 30 s oder die Hälfte des Songs */
val Play.heard get() = s >= 30 || (d > 0 && s >= d * 0.5)

/**
 * Hörstatistik für die Startseite, älteste zuerst. Was davor gehört wurde, kommt aus dem Verlauf; dort
 * steht nicht, wie lange – es zählt als ganz gehört.
 */
fun allPlays(logged: List<Play>, history: List<HistoryEntry>): List<Play> {
    val since = logged.minOfOrNull { it.t } ?: Long.MAX_VALUE
    val before = history.filter { it.playedAt < since }.map { (t, at) ->
        Play(at, t.duration.toLong().coerceAtLeast(30), t.source, t.id, t.title, t.artist.orEmpty(), t.album, t.artworkUrl, t.duration)
    }
    return (before + logged).sortedBy { it.t }
}
