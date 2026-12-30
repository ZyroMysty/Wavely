package app.wavely.android.feature.home

import androidx.compose.ui.graphics.vector.ImageVector
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.Play
import app.wavely.android.core.ui.Icons
import app.wavely.android.player.SmartShuffle
import app.wavely.android.youtube.Matches
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlinx.serialization.Serializable

/*
 * Automatische Playlists aus der Hörstatistik (wie `native/src/auto_playlists.rs`). Eine neue
 * braucht nur eine Regel und einen Eintrag in [AutoPlaylist]; die Kennung ist dauerhaft.
 */

/** Alles, was eine Regel braucht. [plays]: älteste zuerst */
class AutoInput(val plays: List<Play>, val now: Long, val weekStart: Long, val monthStart: Long)

/** [at]: zuletzt gehört bzw. entdeckt */
@Serializable
data class AutoSong(val track: Track = Track(), val at: Long = 0)

enum class AutoPlaylist(
    val id: String,
    val title: String,
    val description: String,
    val icon: ImageVector,
    /** Wird montags erneuert, sonst täglich */
    private val weekly: Boolean,
    /** Mit weniger Songs erscheint die Liste nicht auf der Startseite */
    val minSongs: Int,
    val emptyHint: String,
    val rule: (AutoInput) -> List<AutoSong>,
) {
    TOP_MONTH(
        "top-month", "Deine Top 50 diesen Monat", "Deine meistgehörten Songs seit Monatsbeginn", Icons.Insights, false, 5,
        "Diesen Monat hast du noch zu wenig gehört – nach ein paar Songs erscheinen hier deine Lieblinge.", ::topMonth,
    ),
    DISCOVERED_WEEK(
        "discovered-week", "Entdeckt diese Woche", "Songs, die du diese Woche zum ersten Mal gehört hast", Icons.NewReleases, false, 3,
        "Diese Woche hast du noch keine neuen Songs entdeckt.", ::discoveredWeek,
    ),
    FORGOTTEN(
        "forgotten", "Lange nicht gehört", "Früher oft gehört, seit Wochen nicht mehr", Icons.History, true, 5,
        "Dafür ist dein Verlauf noch zu kurz: Hier landen Songs, die du früher oft gehört hast und seit Wochen nicht mehr.", ::forgotten,
    );

    /** Zeitraum, für den gebaut wird (Tag bzw. Montag der Woche, Tage seit 1970) */
    fun period(today: LocalDate): Long = (if (weekly) monday(today) else today).toEpochDay()

    /** Neuer Zeitraum – oder bisher zu wenig Songs, dann lohnt es sich, öfter nachzusehen */
    fun stale(built: BuiltAuto?, today: LocalDate) = built == null || built.period != period(today) || built.songs.size < minSongs

    companion object {
        fun find(id: String) = entries.firstOrNull { it.id == id }

        fun buildAll(plays: List<Play>, now: Long, zone: ZoneId, old: SavedAuto = SavedAuto()): SavedAuto {
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            fun start(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val input = AutoInput(plays, now, start(monday(today)), start(today.withDayOfMonth(1)))
            return SavedAuto(entries.associate { a ->
                a.id to (old.lists[a.id]?.takeUnless { a.stale(it, today) } ?: BuiltAuto(a.rule(input), now, a.period(today)))
            })
        }

        private fun monday(day: LocalDate) = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    }
}

@Serializable
data class BuiltAuto(val songs: List<AutoSong> = emptyList(), val updatedAt: Long = 0, val period: Long = 0) {
    val tracks get() = songs.map { it.track }
}

/** `auto_playlists.json` wie am PC */
@Serializable
data class SavedAuto(val lists: Map<String, BuiltAuto> = emptyMap())

/** Hörstatistik eines Songs */
private class SongStats(val first: Long) {
    /** Aus dem jüngsten Eintrag (aktuelle Quelle und Cover) */
    var track = Track()
    var last = 0L
    /** Wirklich gehört, insgesamt und seit Beginn des Zeitraums */
    var plays = 0
    var playsSince = 0
    var secondsSince = 0L
    var lastSince = 0L
}

/** Derselbe Song aus verschiedenen Quellen zählt zusammen */
private fun songKey(t: Track) = Matches.normalize(t.title).ifEmpty { t.key } + "|" + SmartShuffle.artistOf(t).orEmpty()

private fun stats(plays: List<Play>, since: Long): Collection<SongStats> {
    val map = LinkedHashMap<String, SongStats>()
    for (p in plays) {
        val track = p.toTrack()
        if (track.title.isEmpty() && track.id.isEmpty()) continue
        val s = map.getOrPut(songKey(track)) { SongStats(p.t) }
        if (p.t >= s.last) {
            s.last = p.t
            s.track = track
        }
        if (!p.heard) continue
        s.plays++
        if (p.t >= since) {
            s.playsSince++
            s.secondsSince += p.s
            s.lastSince = maxOf(s.lastSince, p.t)
        }
    }
    return map.values
}

/** Meistgehört seit Monatsbeginn (Gleichstand: länger gehört, dann zuletzt gehört) */
private fun topMonth(input: AutoInput) = stats(input.plays, input.monthStart).filter { it.playsSince > 0 }
    .sortedWith(compareByDescending<SongStats> { it.playsSince }.thenByDescending { it.secondsSince }.thenByDescending { it.lastSince })
    .take(50).map { AutoSong(it.track, it.lastSince) }

/** Diese Woche zum ersten Mal gehört, neueste zuerst */
private fun discoveredWeek(input: AutoInput) = stats(input.plays, input.weekStart).filter { it.first >= input.weekStart && it.playsSince > 0 }
    .sortedByDescending { it.first }.take(100).map { AutoSong(it.track, it.first) }

/** Mindestens viermal gehört, seit vier Wochen nicht mehr (meistgehörte zuerst) */
private fun forgotten(input: AutoInput) = stats(input.plays, 0).filter { it.plays >= 4 && it.last < input.now - 28 * DAY_MS }
    .sortedWith(compareByDescending<SongStats> { it.plays }.thenByDescending { it.last })
    .take(50).map { AutoSong(it.track, it.last) }
