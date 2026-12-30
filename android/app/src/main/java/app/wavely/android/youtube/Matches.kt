package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Zuordnung zu YouTube Music: Songs von Spotify und SoundCloud (und lokale Songs anderer Geräte)
 * laufen über den passenden YouTube-Song, wie in `native/src/resolve.rs`.
 */
class Matches(private val files: JsonFiles, private val search: suspend (String) -> List<Track>) {
    private val map = ConcurrentHashMap(files.read<Map<String, String>>(FILE).orEmpty())

    /** YouTube-Video zum Song (YouTube-Songs direkt) */
    suspend fun videoId(track: Track): String {
        if (track.source == Track.YOUTUBE) return track.id
        // Gleiches Schlüssel-Format wie am PC (lokale Songs mit Präfix)
        val key = if (track.source == Track.LOCAL) "local:${track.id}" else track.id
        map[key]?.let { return it }
        val artist = track.artist.orEmpty().substringBefore(",").trim()
        val best = best(track, search("$artist ${track.title}".trim()))
            ?: throw WavelyException(Cause.UNAVAILABLE, "Kein passender Song bei YouTube Music gefunden")
        map[key] = best.id
        files.write(FILE, map.toMap())
        return best.id
    }

    companion object {
        private const val FILE = "spotify/matches.json"

        /** Bewertung: gleiche Länge (wichtigstes Merkmal), gleicher Titel, gleicher Künstler */
        fun best(track: Track, found: List<Track>): Track? {
            val title = normalize(track.title)
            val artist = track.artist.orEmpty().substringBefore(",").trim().lowercase()
            return found.take(10).maxByOrNull { t ->
                val diff = if (t.duration > 0) abs(t.duration - track.duration) else 30.0
                var score = -diff.coerceAtMost(60.0)
                val name = normalize(t.title)
                if (name == title) score += 20 else if (name.contains(title) || title.contains(name)) score += 8
                if (t.artists.any { it.name.lowercase() == artist }) score += 15
                score
            }
        }

        /** Titel vergleichbar machen: Klammerzusätze und „- Remastered“ weg, nur Buchstaben und Ziffern */
        fun normalize(title: String): String {
            val out = StringBuilder()
            var depth = 0
            for (c in title) when {
                c == '(' || c == '[' -> depth++
                (c == ')' || c == ']') && depth > 0 -> depth--
                depth == 0 -> out.append(c)
            }
            return out.toString().substringBefore(" - ").filter(Char::isLetterOrDigit).lowercase()
        }
    }
}
