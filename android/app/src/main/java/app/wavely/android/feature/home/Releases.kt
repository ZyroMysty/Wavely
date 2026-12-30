package app.wavely.android.feature.home

import app.wavely.android.core.model.Track
import app.wavely.android.youtube.YtCollection
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable

@Serializable
data class Release(
    val source: String = "",
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val art: String? = null,
    val single: Boolean = false,
    /** Erscheinungstag (Unix-ms) */
    val date: Long = 0,
    /** Wann Wavely sie zum ersten Mal gefunden hat */
    val found: Long = 0,
) {
    /** „Eminem · Album · Vor 3 Tagen“ */
    fun subtitle(now: Long): String {
        val days = (now - date).coerceAtLeast(0) / DAY_MS
        val age = when (days) {
            0L -> "Heute"
            1L -> "Gestern"
            else -> "Vor $days Tagen"
        }
        return "$artist · ${if (single) "Single" else "Album"} · $age"
    }
}

/** `new_releases.json` wie am PC */
@Serializable
data class Releases(
    val checkedAt: Long = 0,
    /** Bis dahin auf der Startseite gesehen */
    val seenAt: Long = 0,
    val items: List<Release> = emptyList(),
    /** Schon nachgeschlagene Alben → Erscheinungstag (0 = unbekannt), damit jedes nur einmal geprüft wird */
    val dates: Map<String, Long> = emptyMap(),
) {
    fun due(now: Long) = now - checkedAt > EVERY_MS

    fun recent(now: Long) = items.filter { it.date >= now - DAYS * DAY_MS }

    companion object {
        /** So viele Tage zurück */
        const val DAYS = 28L

        /** Höchstens so oft neu suchen */
        const val EVERY_MS = 6L * 60 * 60 * 1000
    }
}

/** Künstler, die du oft hörst (YouTube-Kanäle, beliebteste zuerst) */
fun favoriteArtists(songs: List<OwnSong>): List<String> {
    val points = LinkedHashMap<String, Double>()
    for (s in songs) {
        val id = s.track.artists.firstOrNull()?.id ?: continue
        if (s.track.source == Track.YOUTUBE && id.startsWith("UC")) points.merge(id, s.score, Double::plus)
    }
    return points.entries.filter { it.value >= 1.5 }.sortedByDescending { it.value }.take(12).map { it.key }
}

/**
 * Alben und Singles deiner Künstler aus den letzten Wochen, neueste zuerst (wie `build_releases` in
 * `native/src/home.rs`). `null`: YouTube nicht erreichbar.
 */
suspend fun findReleases(
    old: Releases,
    artists: List<String>,
    now: Long,
    today: LocalDate,
    albums: suspend (artist: String) -> List<YtCollection>,
    dateOf: suspend (album: String) -> Long?,
): Releases? = coroutineScope {
    val turns = Semaphore(3)
    val lists = artists.map { id -> async { turns.withPermit { quiet { albums(id) } } } }.awaitAll()
    if (artists.isNotEmpty() && lists.all { it == null }) return@coroutineScope null
    // Im Januar zählt auch noch Dezember
    val minYear = if (today.monthValue == 1) today.year - 1 else today.year
    val candidates = lists.filterNotNull().flatten().filter { (it.year ?: 0) >= minYear }.distinctBy { it.id }
    // Nur Alben behalten, die noch auf den Künstlerseiten stehen
    val dates = candidates.map { a -> async { a.id to (old.dates[a.id] ?: turns.withPermit { quiet { dateOf(a.id) } } ?: 0L) } }.awaitAll().toMap()
    val foundBefore = old.items.associate { it.id to it.found }
    val items = candidates.mapNotNull { a ->
        val date = dates.getValue(a.id)
        if (date < now - Releases.DAYS * DAY_MS || date > now + DAY_MS) return@mapNotNull null
        Release(Track.YOUTUBE, a.id, a.title, a.subtitle.orEmpty(), a.artworkUrl, a.single, date, foundBefore[a.id] ?: now)
    }
    fun plain(text: String) = text.lowercase().filter(Char::isLetterOrDigit)
    old.copy(
        checkedAt = now,
        items = items.distinctBy { plain(it.title) + "|" + plain(it.artist.substringBefore(',')) }.sortedByDescending { it.date }.take(20),
        dates = dates,
    )
}

private suspend fun <T> quiet(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
