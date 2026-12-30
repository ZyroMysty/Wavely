package app.wavely.android.feature.home

import app.wavely.android.core.model.Track
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.serialization.Serializable

@Serializable
data class DailyMix(val title: String = "", val subtitle: String = "", val art: String? = null, val tracks: List<Track> = emptyList())

/** `daily_mixes.json` wie am PC */
@Serializable
data class DailyMixes(
    /** Tag, für den gemischt wurde („JJJJ-MM-TT“, Ortszeit) */
    val day: String = "",
    val mixes: List<DailyMix> = emptyList(),
) {
    fun isFor(date: LocalDate) = day == date.toString()
}

private class Artist(val name: String) {
    var score = 0.0
    val songs = mutableListOf<Track>()
}

/**
 * Ein bis drei Mixe aus je ein paar deiner Künstler: bekannte Lieblingssongs plus neue aus dem [radio]
 * dieser Songs (wie `build_mixes` in `native/src/home.rs`). `null`: YouTube nicht erreichbar.
 */
suspend fun buildMixes(songs: List<OwnSong>, random: Random = Random.Default, radio: suspend (String) -> List<Track>): List<DailyMix>? {
    val artists = LinkedHashMap<String, Artist>()
    for (s in songs) {
        val name = firstArtist(s.track).ifEmpty { continue }
        artists.getOrPut(name.lowercase()) { Artist(name) }.apply {
            score += s.score
            this.songs += s.track
        }
    }
    val top = artists.values.filter { it.score >= 1.5 }.sortedByDescending { it.score }
    if (top.isEmpty()) return emptyList()
    val count = if (top.size <= 2) 1 else if (top.size <= 5) 2 else 3

    // Eigene Songs gelten als bekannt; ein neuer Song kommt nur in einem Mix vor
    val used = songs.mapTo(HashSet()) { it.track.key }
    var tried = false
    var reached = false
    val mixes = mutableListOf<DailyMix>()
    for (g in 0 until count) {
        // Künstler reihum verteilen: jeder Mix bekommt beliebte und weniger gehörte
        val group = top.drop(g).filterIndexed { i, _ -> i % count == 0 }.take(3)
        val known = group.flatMap { it.songs.take(10) }.take(30).shuffled(random).take(18)
        val seeds = group.mapNotNull { a -> a.songs.firstOrNull { it.source == Track.YOUTUBE } }
        val found = mutableListOf<Track>()
        for (seed in seeds) {
            tried = true
            val list = try {
                radio(seed.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            reached = true
            found += list.filter { it.key !in used }.take(25).filter { used.add(it.key) }
        }
        // Höchstens 4 neue je Künstler, damit der Mix abwechslungsreich bleibt
        val fresh = found.shuffled(random).groupBy { firstArtist(it).lowercase() }.values.flatMap { it.take(4) }.shuffled(random).take(50 - known.size)
        if (known.size + fresh.size < 10) continue
        val names = group.map { it.name }
        mixes += DailyMix(
            title = "Tagesmix ${mixes.size + 1}",
            subtitle = when (names.size) {
                1 -> "Mit ${names[0]}"
                2 -> "Mit ${names[0]} und ${names[1]}"
                else -> "Mit ${names[0]}, ${names[1]} und mehr"
            },
            art = group.first().songs.firstNotNullOfOrNull { it.artworkUrl },
            tracks = spread(interleave(known, fresh, 2)),
        )
    }
    return if (tried && !reached) null else mixes
}
