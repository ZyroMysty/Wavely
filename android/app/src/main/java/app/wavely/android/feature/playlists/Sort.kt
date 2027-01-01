package app.wavely.android.feature.playlists

import app.wavely.android.core.model.Track

/** Sortierung einer Songliste (wie `native/src/sort.rs`); gemerkt je Liste in der Einstellung `listSort` */
enum class SortField(val id: String, val label: String, val ascending: String = "A–Z", val descending: String = "Z–A") {
    TITLE("title", "Titel"),
    ARTIST("artist", "Künstler"),
    ALBUM("album", "Album"),
    DURATION("duration", "Dauer", "Kürzeste zuerst", "Längste zuerst"),
    ADDED("added", "Hinzugefügt", "Älteste zuerst", "Neueste zuerst"),
}

/** [field] `null` = Standard bzw. eigene Reihenfolge */
data class SortMode(val field: SortField? = null, val desc: Boolean = false) {
    /** „title-asc“, „added-desc“ … (leer = Standard) */
    val setting: String get() = this.field?.let { "${it.id}-${if (desc) "desc" else "asc"}" }.orEmpty()

    /** Text auf dem Knopf */
    val label: String
        get() {
            val f = this.field ?: return "Sortieren"
            val direction = if (desc) f.descending else f.ascending
            return if (f == SortField.DURATION || f == SortField.ADDED) direction else "${f.label} $direction"
        }

    /** Feld neu gewählt: „Hinzugefügt“ zuerst die neuesten, sonst aufsteigend */
    fun pick(next: SortField) = if (next == field) this else SortMode(next, next == SortField.ADDED)

    companion object {
        fun parse(s: String?): SortMode {
            val field = SortField.entries.firstOrNull { it.id == s?.substringBefore('-') } ?: return SortMode()
            return SortMode(field, s?.substringAfter('-', "asc") == "desc")
        }
    }
}

/** Text zum Vergleichen: Groß/klein und Umlaute bzw. Akzente egal */
private fun fold(s: String?): String = buildString { s.orEmpty().trim().lowercase().forEach { append(plainLetter(it) ?: it) } }

/** Neue Reihenfolge; gleiche Werte behalten ihre, fehlende stehen immer am Ende (auch absteigend) */
fun <T> List<T>.sortedFor(mode: SortMode, track: (T) -> Track, added: (T) -> Long): List<T> {
    fun <K : Comparable<K>> by(key: (T) -> K?): Comparator<T> {
        val values = associateWith(key)
        val order = if (mode.desc) reverseOrder<K>() else naturalOrder()
        return Comparator { a, b -> compareValuesBy(a, b, nullsLast(order)) { values[it] } }
    }
    fun text(value: (Track) -> String?) = by { fold(value(track(it))).ifEmpty { null } }
    // Bei gleichem Künstler bzw. Album nach Titel, damit die Liste ruhig aussieht
    val byTitle = compareBy<T> { fold(track(it).title) }
    return when (mode.field) {
        null -> this
        SortField.TITLE -> sortedWith(text { it.title })
        SortField.ARTIST -> sortedWith(text { t -> t.artist?.ifBlank { null } ?: t.artists.firstOrNull()?.name }.then(byTitle))
        SortField.ALBUM -> sortedWith(text { it.album }.then(byTitle))
        SortField.DURATION -> sortedWith(by { x -> (track(x).duration * 1000).toLong().takeIf { it > 0 } })
        // Zeitpunkte unbekannt (YouTube): Reihenfolge der Playlist gilt als Reihenfolge des Hinzufügens
        SortField.ADDED -> if (none { added(it) > 0 }) { if (mode.desc) reversed() else this } else sortedWith(by { x -> added(x).takeIf { it > 0 } })
    }
}
