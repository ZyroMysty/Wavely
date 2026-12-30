package app.wavely.android.feature.playlists

import app.wavely.android.core.model.Track
import kotlin.math.abs

/**
 * Doppelte Songs erkennen (wie `native/src/dedupe.rs`): derselbe Song aus verschiedenen Quellen über
 * bereinigten Titel, Künstler und Länge. Zusätze wie „(Official Video)“ oder „feat. …“ zählen nicht;
 * „(Live)“, „(Remix)“ oder „(Acoustic)“ bleiben, weil das andere Fassungen sind.
 */
data class SongKey(
    val title: String,
    /** Bereinigte Künstlernamen (mindestens der Hauptkünstler) */
    val artists: List<String>,
    /** Sekunden, 0 = unbekannt */
    val duration: Double,
) {
    fun matches(other: SongKey): Boolean {
        if (title.isEmpty() || title != other.title) return false
        // Beide Künstler bekannt: mindestens einer muss übereinstimmen
        if (artists.isNotEmpty() && other.artists.isNotEmpty() && artists.none { it in other.artists }) return false
        return duration <= 0 || other.duration <= 0 || abs(duration - other.duration) <= TOLERANCE
    }

    companion object {
        /** So weit dürfen die Längen auseinanderliegen (Sekunden), z. B. Stille oder Intro im Video */
        private const val TOLERANCE = 5.0

        fun of(track: Track): SongKey {
            val names = track.artists.map { it.name }.ifEmpty { listOfNotNull(track.artist) }
            // Gäste im Titel („Song (feat. X)“) zählen auch als Künstler
            val artists = (names.flatMap(::splitArtists) + titleGuests(track.title)).map(::normalizeArtist).filter { it.isNotEmpty() }.distinct()
            return SongKey(normalizeTitle(track.title, artists), artists, track.duration)
        }
    }
}

object Dedupe {
    fun sameSong(a: Track, b: Track) = a.sameAs(b) || SongKey.of(a).matches(SongKey.of(b))

    /** Erster Song aus [list], der derselbe Song wie [track] ist, aber ein anderer Eintrag */
    fun findOther(track: Track, list: List<Track>): Track? {
        val key = SongKey.of(track)
        return list.firstOrNull { !it.sameAs(track) && key.matches(SongKey.of(it)) }
    }

    /** Doppelte zusammenfassen: Positionen der ersten Vorkommen */
    fun merged(list: List<Track>): List<Int> {
        val kept = HashMap<String, MutableList<SongKey>>()
        val entries = HashSet<String>()
        return list.indices.filter { i ->
            val key = SongKey.of(list[i])
            val same = kept.getOrPut(key.title) { mutableListOf() }
            if (list[i].key in entries || same.any { it.matches(key) }) return@filter false
            entries += list[i].key
            same += key
            true
        }
    }

    /** Quelle für Hinweise */
    fun sourceLabel(source: String) = when (source) {
        Track.YOUTUBE -> "YouTube"
        Track.SPOTIFY -> "Spotify"
        Track.SOUNDCLOUD -> "SoundCloud"
        Track.LOCAL -> "lokale Datei"
        else -> "andere Quelle"
    }
}

/** Zusätze in Klammern, die nichts an der Aufnahme ändern */
private val NOISE = setOf(
    "official", "offizielles", "video", "audio", "lyric", "lyrics", "visualizer", "visualiser", "hd", "hq", "4k", "mv",
    "m/v", "explicit", "clean", "feat", "feat.", "ft", "ft.", "featuring", "with", "prod", "prod.", "remaster", "remastered",
    "color coded", "topic",
)

/** Umlaute und Akzente wie Grundbuchstaben; `null` = kein solcher Buchstabe */
internal fun plainLetter(c: Char): String? = when (c) {
    'ä', 'á', 'à', 'â', 'ã', 'å' -> "a"
    'ö', 'ó', 'ò', 'ô', 'õ', 'ø' -> "o"
    'ü', 'ú', 'ù', 'û' -> "u"
    'é', 'è', 'ê', 'ë' -> "e"
    'í', 'ì', 'î', 'ï' -> "i"
    'ñ' -> "n"
    'ç' -> "c"
    'ß' -> "ss"
    else -> null
}

/** Kleinbuchstaben, Umlaute und Akzente vereinfacht, Satzzeichen weg, Leerzeichen zusammengefasst */
private fun simplify(text: String): String = buildString {
    for (c in text.lowercase()) append(
        plainLetter(c) ?: when (c) {
            '&' -> " and "
            '$' -> "s"
            // Apostrophe verbinden („don't“ = „dont“)
            '\'', '’', '`', '´' -> ""
            else -> if (c.isLetterOrDigit() || c.isSurrogate()) c.toString() else " "
        },
    )
}.split(' ').filter { it.isNotEmpty() }.joinToString(" ")

private val SEPARATORS = listOf(" feat. ", " feat ", " ft. ", " ft ", " featuring ", " & ", " x ", " und ", " and ", " with ", " vs. ", " vs ")

/** Mehrere Künstler in einem Namen („A, B & C“, „A feat. B“, „A x B“) */
private fun splitArtists(name: String): List<String> =
    SEPARATORS.fold(" ${name.lowercase()} ") { t, s -> t.replace(s, ",") }.split(',', ';', '/', '+').map { it.trim() }.filter { it.isNotEmpty() }

/** „Künstler - Topic“, „KünstlerVEVO“ und „Official“ weg */
private fun normalizeArtist(name: String): String {
    val a = listOf(" topic", " official", " vevo", "vevo").fold(simplify(name)) { a, suffix -> a.removeSuffix(suffix).trim().ifEmpty { a } }
    return a.removePrefix("the ")
}

/** Gäste aus „(feat. X)“, „[ft. X]“ oder „feat. X“ am Ende des Titels */
private fun titleGuests(title: String): List<String> {
    for (marker in listOf("feat. ", "feat ", "ft. ", "featuring ")) {
        val at = title.indexOf(marker, ignoreCase = true)
        // Nur als eigenes Wort
        if (at < 0 || (at > 0 && title[at - 1].isLetterOrDigit())) continue
        return splitArtists(title.substring(at + marker.length).takeWhile { it !in ")]-|" })
    }
    return emptyList()
}

/** Innerste Klammer (rund oder eckig) */
private val BRACKET = Regex("[(\\[]([^()\\[\\]]*)[)\\]]")

/** Titel ohne Zusätze, Gäste und vorangestellten Künstler („Künstler - Titel“ bei YouTube) */
private fun normalizeTitle(title: String, artists: List<String>): String {
    var t = title
    while (true) {
        val m = BRACKET.find(t) ?: break
        val inner = simplify(m.groupValues[1])
        t = t.replaceRange(m.range, if (isNoise(inner, bracket = true)) " " else " $inner ")
    }
    // „feat. X“ ohne Klammern am Ende
    listOf(" feat. ", " feat ", " ft. ", " featuring ").map { t.indexOf(it, ignoreCase = true) }.firstOrNull { it >= 0 }?.let { t = t.take(it) }
    // Zusätze nach „ - “ oder „ | “ wie „- Official Video“, „| Lyrics“
    var parts = t.replace('\u00a0', ' ').split(" - ")
    if (parts.size == 1) parts = t.split(" | ")
    parts = parts.filterNot { isNoise(simplify(it), bracket = false) }
    // „Künstler - Titel“: vorne stehenden Künstler weglassen
    if (parts.size >= 2 && (listOf(parts[0]) + splitArtists(parts[0])).any { normalizeArtist(it) in artists }) parts = parts.drop(1)
    return simplify(parts.joinToString(" "))
}

/** Zusatz ohne Bedeutung für die Aufnahme? In Klammern zählt auch „feat. …“ oder „with …“ am Anfang */
private fun isNoise(s: String, bracket: Boolean): Boolean =
    s.isEmpty() || s in NOISE || (bracket && s.substringBefore(' ') in NOISE) || "official" in s || "remaster" in s ||
        s.endsWith(" video") || s.endsWith(" audio") || s.endsWith(" lyrics")
