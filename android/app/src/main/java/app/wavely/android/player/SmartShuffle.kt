package app.wavely.android.player

import app.wavely.android.core.model.Track
import kotlin.math.pow
import kotlin.random.Random

/**
 * Zufall, der sich zufälliger anfühlt (wie `native/src/shuffle.rs`): derselbe Künstler nicht direkt
 * hintereinander, kürzlich Gehörtes ans Ende, gelikte Songs etwas öfter weiter vorne.
 */
class SmartShuffle(
    /** „quelle:id“ → wie lange her (0 = zuletzt gehört) */
    private val recent: Map<String, Int> = emptyMap(),
    /** „quelle:id“ der gelikten Songs */
    private val liked: Set<String> = emptySet(),
    private val random: Random = Random.Default,
) {
    fun order(list: List<Track>, first: Track?): List<Track> {
        fun key() = random.nextDouble(1e-9, 1.0)
        // Gewichteter Zufall: Schlüssel u^(1/w), größter zuerst
        val fresh = mutableListOf<Pair<Double, Track>>()
        val heard = mutableListOf<Pair<Int, Track>>()
        for (t in list) {
            val ago = recent[t.key]
            if (ago != null) heard += ago to t else fresh += key().pow(1 / (if (t.key in liked) LIKED_WEIGHT else 1.0)) to t
        }
        // Höchstens ein Drittel nach hinten, sonst wäre bei viel Gehörtem kaum noch Zufall übrig
        heard.sortBy { it.first }
        val limit = list.size / 3
        heard.drop(limit).forEach { fresh += key() to it.second }
        fresh.sortByDescending { it.first }

        val window = mutableListOf<String>()
        first?.let(::artistOf)?.let(window::add)
        return spread(fresh.map { it.second }, window) + spread(heard.take(limit).asReversed().map { it.second }, window)
    }

    /** Reihenfolge möglichst beibehalten, aber Songs der letzten Künstler nach hinten schieben */
    private fun spread(list: List<Track>, window: MutableList<String>): List<Track> {
        val rest = list.mapTo(ArrayList()) { artistOf(it) to it }.apply { reverse() }
        val counts = rest.mapNotNull { it.first }.groupingBy { it }.eachCount().toMutableMap()
        val most = counts.values.maxOrNull() ?: 0
        val byMost = if (most > 1) ((list.size - 1) / (most - 1) - 1).coerceAtLeast(0) else ARTIST_GAP
        val gap = minOf(ARTIST_GAP, (counts.size - 1).coerceAtLeast(0), byMost).coerceAtLeast(1)
        val out = ArrayList<Track>(list.size)
        while (rest.isNotEmpty()) {
            val near = window.takeLast(gap)
            val n = rest.size
            // Künstler mit so vielen übrigen Songs, dass der Abstand sonst nicht mehr reicht, zuerst
            val urgent = counts.entries.filter { (a, c) -> c > 1 && c * (gap + 1) >= n && a !in near }.maxByOrNull { it.value }?.key
            val pick = if (urgent != null) {
                rest.indexOfLast { it.first == urgent }
            } else {
                (n - 1 downTo (n - LOOKAHEAD).coerceAtLeast(0)).firstOrNull { i -> rest[i].first.let { it == null || it !in near } } ?: (n - 1)
            }
            val (artist, track) = rest.removeAt(pick)
            artist?.let { a -> counts[a] = counts.getValue(a) - 1 }
            window += artist.orEmpty()
            out += track
        }
        return out
    }

    companion object {
        /** So viele der zuletzt gehörten Songs kommen ans Ende */
        const val RECENT_COUNT = 50
        private const val ARTIST_GAP = 3
        private const val LIKED_WEIGHT = 1.6
        private const val LOOKAHEAD = 64

        fun artistOf(t: Track): String? = (t.artists.firstOrNull()?.name ?: t.artist?.substringBefore(","))
            ?.lowercase()?.removeSuffix(" - topic")?.trim()?.takeIf { it.isNotEmpty() }
    }
}
