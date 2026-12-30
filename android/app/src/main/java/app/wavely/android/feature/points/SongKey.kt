package app.wavely.android.feature.points

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.fnvHash
import java.util.Locale
import kotlin.math.abs

/**
 * Vergleichbare Form eines Songs, egal aus welcher Quelle (wie `native/src/dedupe.rs`): bereinigter
 * Titel, Künstler und Länge. Daraus entsteht die ID der Buchung in der Cloud – jede Abweichung vom PC
 * würde denselben Song doppelt zählen (geprüft in `PointsReferenceTest`).
 */
data class SongKey(val title: String, val artists: List<String>, /** Sekunden, 0 = unbekannt */ val duration: Double) {
    val mainArtist: String? get() = artists.firstOrNull()

    fun matches(other: SongKey): Boolean = when {
        title.isEmpty() || title != other.title -> false
        // Beide Künstler bekannt: mindestens einer muss übereinstimmen
        artists.isNotEmpty() && other.artists.isNotEmpty() && artists.none { it in other.artists } -> false
        else -> duration <= 0 || other.duration <= 0 || abs(duration - other.duration) <= TOLERANCE
    }

    companion object {
        /** So weit dürfen die Längen auseinanderliegen (Sekunden) */
        private const val TOLERANCE = 5.0

        /** Zusätze, die nichts an der Aufnahme ändern */
        private val NOISE = setOf(
            "official", "offizielles", "video", "audio", "lyric", "lyrics", "visualizer", "visualiser", "hd", "hq", "4k", "mv",
            "explicit", "clean", "feat", "ft", "featuring", "with", "prod", "remaster", "remastered", "color coded", "topic",
        )

        fun of(track: Track): SongKey {
            val names = track.artists.map { it.name }.ifEmpty { listOfNotNull(track.artist) }
            // Gäste im Titel zählen auch als Künstler
            val artists = (names.flatMap(::splitArtists) + titleGuests(track.title)).map(::normalizeArtist).filter { it.isNotEmpty() }.distinct()
            return SongKey(normalizeTitle(track.title, artists), artists, track.duration)
        }

        private fun String.lower() = lowercase(Locale.ROOT)

        /** Kleinbuchstaben, Umlaute und Akzente vereinfacht, Satzzeichen weg, Leerzeichen zusammengefasst */
        private fun simplify(text: String): String {
            val out = StringBuilder(text.length)
            text.codePoints().forEach { upper ->
                // „İ“ wird am PC zu „i“ und einem Punkt-Zeichen, das wie ein Satzzeichen zählt
                if (upper == 0x130) {
                    out.append("i ")
                    return@forEach
                }
                when (val c = Character.toLowerCase(upper)) {
                    'ä'.code, 'á'.code, 'à'.code, 'â'.code, 'ã'.code, 'å'.code -> out.append('a')
                    'ö'.code, 'ó'.code, 'ò'.code, 'ô'.code, 'õ'.code, 'ø'.code -> out.append('o')
                    'ü'.code, 'ú'.code, 'ù'.code, 'û'.code -> out.append('u')
                    'é'.code, 'è'.code, 'ê'.code, 'ë'.code -> out.append('e')
                    'í'.code, 'ì'.code, 'î'.code, 'ï'.code -> out.append('i')
                    'ñ'.code -> out.append('n')
                    'ç'.code -> out.append('c')
                    'ß'.code -> out.append("ss")
                    '&'.code -> out.append(" and ")
                    '$'.code -> out.append('s')
                    // Apostrophe verbinden („don't“ = „dont“)
                    '\''.code, '’'.code, '`'.code, '´'.code -> Unit
                    else -> if (isAlphanumeric(c)) out.appendCodePoint(c) else out.append(' ')
                }
            }
            return out.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        }

        private fun isAlphanumeric(c: Int) = Character.isAlphabetic(c) || when (Character.getType(c).toByte()) {
            Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
            else -> false
        }

        /** „A, B & C“, „A feat. B“, „A x B“ */
        private fun splitArtists(name: String): List<String> {
            var text = " ${name.lower()} "
            for (sep in listOf(" feat. ", " feat ", " ft. ", " ft ", " featuring ", " & ", " x ", " und ", " and ", " with ", " vs. ", " vs ")) text = text.replace(sep, ",")
            return text.split(',', ';', '/', '+').map { it.trim() }.filter { it.isNotEmpty() }
        }

        /** „Künstler - Topic“, „KünstlerVEVO“ und „Official“ weg */
        private fun normalizeArtist(name: String): String {
            var a = simplify(name)
            for (suffix in listOf(" topic", " official", " vevo", "vevo")) {
                val rest = a.removeSuffix(suffix).trim()
                if (rest.isNotEmpty()) a = rest
            }
            return a.removePrefix("the ")
        }

        /** Gäste aus „(feat. X)“, „[ft. X]“ oder „feat. X“ am Ende des Titels */
        private fun titleGuests(title: String): List<String> {
            val lower = title.lower()
            for (marker in listOf("feat. ", "feat ", "ft. ", "featuring ")) {
                val at = lower.indexOf(marker)
                // Nur als eigenes Wort
                if (at < 0 || (at > 0 && isAlphanumeric(lower.codePointBefore(at)))) continue
                return splitArtists(title.drop(at + marker.length).takeWhile { it !in ")]-|" })
            }
            return emptyList()
        }

        /** Titel ohne Zusätze, Gäste und vorangestellten Künstler */
        private fun normalizeTitle(title: String, artists: List<String>): String {
            var t = title
            // Klammern auflösen, die innerste zuerst: Zusätze fallen weg, der Rest bleibt stehen
            while (true) {
                val end = t.indices.firstOrNull { i -> t[i] in ")]" && t.lastIndexOfAny(charArrayOf('(', '['), i) >= 0 } ?: break
                val start = t.lastIndexOfAny(charArrayOf('(', '['), end)
                val inner = simplify(t.substring(start + 1, end))
                t = t.replaceRange(start, end + 1, if (isNoise(inner, true)) "  " else " $inner ")
            }
            val lower = t.lower()
            listOf(" feat. ", " feat ", " ft. ", " featuring ").map(lower::indexOf).firstOrNull { it >= 0 }?.let { t = t.take(it) }
            // „- Official Video“, „| Lyrics“
            var parts = t.replace('\u00a0', ' ').split(" - ")
            if (parts.size == 1) parts = t.split(" | ")
            parts = parts.filterNot { isNoise(simplify(it), false) }
            // „Künstler - Titel“
            if (parts.size >= 2 && (normalizeArtist(parts[0]) in artists || splitArtists(parts[0]).any { normalizeArtist(it) in artists })) parts = parts.drop(1)
            return simplify(parts.joinToString(" "))
        }

        private fun isNoise(s: String, bracket: Boolean) = s.isEmpty() || s in NOISE || (bracket && s.substringBefore(' ') in NOISE) ||
            "official" in s || "remaster" in s || s.endsWith(" video") || s.endsWith(" audio") || s.endsWith(" lyrics")
    }
}

/** ID der Buchung: gleich für denselben Song, egal aus welcher Quelle und auf welchem Gerät */
fun songId(track: Track): String? = SongKey.of(track).let { key ->
    if (key.title.isEmpty()) null else "ns_" + fnvHash("${key.title}|${key.mainArtist.orEmpty()}")
}
