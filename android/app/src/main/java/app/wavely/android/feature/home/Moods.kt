package app.wavely.android.feature.home

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.youtube.YtMood
import app.wavely.android.youtube.YtMusic

/** Stimmungs-Knopf. [names]: Wörter im Namen bei YouTube Music, [words]: Wörter in eigenen Songs */
enum class Mood(val id: String, val label: String, private val names: List<String>, private val words: List<String>) {
    FOCUS("fokus", "Fokus", listOf("konzentration", "fokus", "focus", "lernen"), listOf("lofi", "lo-fi", "piano", "instrumental", "study", "ambient", "klavier")),
    SPORT("sport", "Sport", listOf("sport", "workout", "training", "fitness"), listOf("workout", "gym", "hardstyle", "edm")),
    CHILL("chill", "Chill", listOf("chill", "entspann", "relax"), listOf("chill", "lofi", "lo-fi", "acoustic", "akustik")),
    PARTY("party", "Party", listOf("party"), listOf("party", "remix", "dance", "club")),
    SLEEP("schlaf", "Einschlafen", listOf("schlaf", "sleep"), listOf("sleep", "schlaf", "lullaby", "ambient"));

    /** Passender Eintrag von YouTube Music, Stimmungen vor Genres */
    fun find(list: List<YtMood>): YtMood? {
        fun matches(m: YtMood) = names.any { it in m.name.lowercase() }
        return list.firstOrNull { it.mood && matches(it) } ?: list.firstOrNull(::matches)
    }

    /** Eigene Songs von Künstlern aus der Stimmung oder mit passenden Wörtern, dazwischen je drei andere */
    fun mix(found: List<Track>, own: List<Track>): List<Track> {
        val artists = found.flatMapTo(HashSet()) { t -> t.artists.map { it.name.lowercase() } }
        val mine = own.filter { t ->
            val text = "${t.title} ${t.album.orEmpty()}".lowercase()
            firstArtist(t).lowercase() in artists || words.any { it in text }
        }.take(30).shuffled().take(12)
        val keys = mine.mapTo(HashSet()) { it.key }
        return spread(interleave(mine, found.filter { it.key !in keys }.take(50 - mine.size), 3))
    }

    /** Playlists von YouTube Music zu dieser Stimmung, gemischt mit eigenen Songs */
    suspend fun load(youtube: YtMusic, own: List<Track>): List<Track> {
        val mood = find(youtube.moods()) ?: throw WavelyException(Cause.UNAVAILABLE, "YouTube Music hat dazu gerade keine Musik")
        return mix(youtube.moodTracks(mood.params), own)
    }
}
