package app.wavely.android.feature.home

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.HistoryEntry

internal const val DAY_MS = 24L * 60 * 60 * 1000

/** Eigener Song mit Punkten (mehr = lieber gehört) */
class OwnSong(val track: Track, val score: Double)

/** Eigene Songs, beliebteste zuerst: Verlauf, Likes und Playlists (wie `own_songs` in `native/src/home.rs`) */
fun ownSongs(history: List<HistoryEntry>, liked: Set<String>, playlists: List<Track>, now: Long): List<OwnSong> {
    val songs = LinkedHashMap<String, Pair<Track, Double>>()
    fun add(track: Track, points: Double) = songs.compute(track.key) { _, old -> (old?.first ?: track) to (old?.second ?: 0.0) + points }
    history.forEach { add(it.track, if (now - it.playedAt < 30 * DAY_MS) 1.0 else 0.5) }
    playlists.forEach { add(it, 0.5) }
    return songs.values
        .map { (t, score) -> OwnSong(t, score + if (t.source == Track.YOUTUBE && t.id in liked) 3.0 else 0.0) }
        .sortedByDescending { it.score }
}

fun firstArtist(t: Track): String = t.artists.firstOrNull()?.name ?: t.artist.orEmpty().substringBefore(',').trim()

/** Abwechselnd ein bekannter Song und [per] neue */
fun interleave(known: List<Track>, fresh: List<Track>, per: Int): List<Track> = buildList {
    val k = known.iterator()
    val f = fresh.iterator()
    while (k.hasNext() || f.hasNext()) {
        if (k.hasNext()) add(k.next())
        repeat(per) { if (f.hasNext()) add(f.next()) }
    }
}

/** Denselben Künstler möglichst nicht zweimal hintereinander (sucht ein paar Songs weiter vorn Ersatz) */
fun spread(tracks: List<Track>): List<Track> {
    val list = tracks.toMutableList()
    fun artist(i: Int) = firstArtist(list[i]).lowercase()
    for (i in 1 until list.size) {
        val previous = artist(i - 1)
        if (artist(i) != previous) continue
        val j = (i + 1 until minOf(list.size, i + 8)).firstOrNull { artist(it) != previous } ?: continue
        list.add(i, list.removeAt(j))
    }
    return list
}
