package app.wavely.android.feature.recap

import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToLong

// Texte für Rückblick und Story, gleich wie in `native/src/story.rs` und `recap.rs`

private val WEEKDAYS = listOf("montags", "dienstags", "mittwochs", "donnerstags", "freitags", "samstags", "sonntags")

/** Zahl mit Tausenderpunkten */
fun formatNumber(n: Long): String = (if (n < 0) "−" else "") + String.format(Locale.ROOT, "%,d", kotlin.math.abs(n)).replace(',', '.')

fun plural(n: Long, one: String, many: String) = "${formatNumber(n)} ${if (n == 1L) one else many}"

/** Anteil in Prozent; „unter 1 %“ statt „0 %“ */
fun percent(part: Long, total: Long): String {
    val p = part * 100 / total.coerceAtLeast(1)
    return if (p == 0L && part > 0) "unter 1 %" else "$p %"
}

fun formatDate(day: Long): String = LocalDate.ofEpochDay(day).run { "$dayOfMonth.$monthValue.$year" }

fun sourceName(src: String) = when (src) {
    "youtube" -> "YouTube Music"
    "spotify" -> "Spotify"
    "soundcloud" -> "SoundCloud"
    "local" -> "Eigene Dateien"
    else -> src
}

private fun daytime(hour: Int) = when (hour) {
    in 0..4 -> "nachts"
    in 5..10 -> "morgens"
    in 11..13 -> "mittags"
    in 14..17 -> "nachmittags"
    in 18..21 -> "abends"
    else -> "spätabends"
}

/** „Am meisten abends (um 19 Uhr) und am liebsten freitags.“ */
fun whenText(s: Stats) = "Am meisten ${daytime(s.peakHour)} (um ${s.peakHour} Uhr) und am liebsten ${WEEKDAYS[s.peakDay]}."

enum class Slide { INTRO, TIME, SONG, TOP_SONGS, ARTIST, TOP_ARTISTS, NEW, POINTS, TYPE, MOMENT, SOURCES, END }

/** Folien in Reihenfolge; weggelassen wird, wofür es keine Daten gibt */
fun slidesFor(s: Stats, discovered: Int): List<Slide> = buildList {
    addAll(listOf(Slide.INTRO, Slide.TIME, Slide.SONG))
    if (s.topSongs.size >= 2) add(Slide.TOP_SONGS)
    if (s.topArtists.isNotEmpty()) add(Slide.ARTIST)
    if (s.topArtists.size >= 2) add(Slide.TOP_ARTISTS)
    if (!s.newArtists.isNullOrEmpty()) add(Slide.NEW)
    if (discovered > 0) add(Slide.POINTS)
    add(Slide.TYPE)
    if (s.moment != null) add(Slide.MOMENT)
    if (s.severalSources) add(Slide.SOURCES)
    add(Slide.END)
}

class StoryTexts(
    val intro: String,
    val rangeShort: String,
    val hours: String,
    /** Leer, wenn es nichts zu vergleichen gibt */
    val compare: String,
    val compareSign: Int,
    val days: String,
    val songValue: String,
    val songExtra: String,
    val artistValue: String,
    val artistExtra: String,
    val typeExtra: String,
    val moment: String,
    val playlistName: String,
) {
    companion object {
        fun of(s: Stats, range: Range, now: Long, offset: Long): StoryTexts {
            val today = localDay(now, offset)
            val date = formatDate(today)
            val year = LocalDate.ofEpochDay(today).year
            val previous = if (range == Range.YEAR) "im Vorjahr bis zum selben Tag" else "in den 30 Tagen davor"
            val hours = s.minutes / 60.0
            val change = s.changePercent
            val top = s.topSongs[0]
            val artist = s.topArtists.firstOrNull()
            return StoryTexts(
                intro = when (range) {
                    Range.YEAR -> "Dein Jahr $year in Wavely – bis heute"
                    Range.ALL -> "Alles, was du in Wavely gehört hast"
                    else -> "Deine letzten 30 Tage in Wavely"
                },
                rangeShort = when (range) {
                    Range.YEAR -> "$year"
                    Range.ALL -> "Insgesamt"
                    else -> "Letzte 30 Tage"
                },
                hours = when {
                    s.minutes < 60 -> "Jede Minute zählt."
                    hours < 10 -> "Das sind ${String.format(Locale.ROOT, "%.1f", hours).replace('.', ',')} Stunden."
                    hours >= 48 -> "Das sind ${formatNumber(hours.roundToLong())} Stunden – mehr als ${formatNumber((hours / 24).toLong())} ganze Tage am Stück."
                    else -> "Das sind ${formatNumber(hours.roundToLong())} Stunden."
                },
                compare = when {
                    change == null -> ""
                    change > 0 -> "${formatNumber(change)} % mehr als $previous"
                    change < 0 -> "${formatNumber(-change)} % weniger als $previous"
                    else -> "Genauso viel wie $previous"
                },
                compareSign = change?.compareTo(0) ?: 0,
                days = "An ${plural(s.days.toLong(), "Tag", "Tagen")} hast du Musik gehört · " +
                    "${plural(s.topSongs.size.toLong(), "Song", "verschiedene Songs")} von ${plural(s.topArtists.size.toLong(), "Künstler", "Künstlern")}",
                songValue = "${formatNumber(top.plays.toLong())}× gehört",
                songExtra = if (top.plays >= 2) "Am häufigsten ${WEEKDAYS[s.topSongWeekday]}" else "",
                artistValue = artist?.let { "${formatNumber(it.seconds / 60)} Minuten" }.orEmpty(),
                artistExtra = artist?.let { "${plural(it.songs.toLong(), "Song", "verschiedene Songs")} · ${percent(it.seconds, s.seconds)} deiner Hörzeit" }.orEmpty(),
                typeExtra = "Am meisten hörst du um ${s.peakHour} Uhr.",
                moment = when (val m = s.moment) {
                    is Moment.Earworm -> "${formatNumber(m.plays.toLong())}× an einem Tag – am ${formatDate(m.day)}"
                    is Moment.Comeback -> "Nach ${m.days} Tagen Pause wieder " + if (m.plays >= 2) "da – und schon ${formatNumber(m.plays.toLong())}× gehört" else "gehört"
                    null -> ""
                },
                playlistName = "Dein Sound · " + when (range) {
                    Range.YEAR -> "$year"
                    Range.ALL -> "Insgesamt ($date)"
                    else -> "30 Tage bis $date"
                },
            )
        }

        /** Hinweis, falls das Punktesammeln erst im Zeitraum angefangen hat */
        fun pointsExtra(startedAt: Long, since: Long, offset: Long) =
            if (startedAt > since) "Seit ${formatDate(localDay(startedAt, offset))} – da hat das Punktesammeln angefangen" else ""
    }
}
