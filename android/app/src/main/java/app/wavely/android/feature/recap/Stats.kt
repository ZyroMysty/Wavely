package app.wavely.android.feature.recap

import app.wavely.android.core.store.Play
import java.time.LocalDate
import java.util.TimeZone
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// Zahlen für Rückblick und Story: reine Berechnung aus der Hörstatistik, gleich wie `native/src/story_stats.rs`

internal const val DAY = 86_400_000L

/** So lange nicht gehört, damit es als „Comeback“ zählt */
private const val COMEBACK_GAP = 60 * DAY

/** Abstand der Ortszeit zu UTC in Millisekunden */
fun localOffset(now: Long = System.currentTimeMillis()): Long = TimeZone.getDefault().getOffset(now).toLong()

/** Tag (seit 1970) in Ortszeit */
fun localDay(t: Long, offset: Long): Long = Math.floorDiv(t + offset, DAY)

/** 0 = Montag */
fun weekday(day: Long): Int = Math.floorMod(day + 3, 7L).toInt()

enum class Range(val id: String, val label: String) {
    WEEK("week", "7 Tage"), MONTH("month", "30 Tage"), YEAR("year", "Dieses Jahr"), ALL("all", "Insgesamt");

    /** Für die Story sind 7 Tage zu wenig, sie zeigt dann 30 */
    val forStory get() = if (this == WEEK) MONTH else this

    companion object {
        fun parse(id: String) = entries.firstOrNull { it.id == id } ?: MONTH
    }
}

/** Zeitraum und der Vergleichszeitraum davor (Unix-Millisekunden, Ende exklusiv) */
data class Period(val since: Long, val until: Long, val previous: Pair<Long, Long>?) {
    companion object {
        fun of(range: Range, now: Long, offset: Long): Period = when (range) {
            Range.WEEK, Range.MONTH -> {
                val length = (if (range == Range.WEEK) 7 else 30) * DAY
                val since = (now - length).coerceAtLeast(0)
                Period(since, now + 1, (since - length).coerceAtLeast(0) to since)
            }
            Range.YEAR -> {
                val year = LocalDate.ofEpochDay(localDay(now, offset)).year
                fun start(y: Int) = (LocalDate.of(y, 1, 1).toEpochDay() * DAY - offset).coerceAtLeast(0)
                val since = start(year)
                val last = start(year - 1)
                // Gleich lange Spanne im Vorjahr
                Period(since, now + 1, last to (last + (now - since)).coerceAtMost(since))
            }
            Range.ALL -> Period(0, now + 1, null)
        }
    }
}

data class SongStat(val play: Play, val plays: Int, val seconds: Long)

data class ArtistStat(val name: String, val seconds: Long, val songs: Int, /** Cover des meistgehörten Songs */ val art: String?)

enum class ListenerType(val title: String, val text: String) {
    NIGHT_OWL("Nachteule", "Deine Musik läuft, wenn andere schlafen – am meisten hörst du nachts."),
    EARLY_BIRD("Frühaufsteher", "Du startest mit Musik in den Tag – am meisten hörst du morgens."),
    DAY_TIME("Tagträumer", "Musik begleitet dich durch den Tag – am meisten hörst du tagsüber."),
    EVENING("Feierabend-Hörer", "Nach Feierabend drehst du auf – am meisten hörst du abends."),
    ALL_DAY("Rund um die Uhr", "Bei dir läuft zu jeder Tageszeit Musik.");

    companion object {
        fun of(hours: LongArray): ListenerType {
            val total = hours.sum()
            if (total == 0L) return ALL_DAY
            val buckets = listOf(
                NIGHT_OWL to listOf(22, 23, 0, 1, 2, 3, 4), EARLY_BIRD to (5..9), DAY_TIME to (10..16), EVENING to (17..21),
            ).map { (type, range) -> type to range.sumOf { hours[it] } }
            // Bei Gleichstand zählt wie am PC der letzte
            val (type, best) = buckets.reduce { a, b -> if (b.second >= a.second) b else a }
            return if (best < total * 0.35) ALL_DAY else type
        }
    }
}

/** Besonderer Moment des Zeitraums */
sealed interface Moment {
    val song: Play

    /** An einem Tag rauf und runter gehört */
    data class Earworm(override val song: Play, val plays: Int, val day: Long) : Moment

    /** Nach langer Pause wieder gehört */
    data class Comeback(override val song: Play, val days: Long, val plays: Int) : Moment
}

class Stats(
    val seconds: Long,
    /** Hörzeit im Zeitraum davor (`null`: kein Vergleich möglich) */
    val previousSeconds: Long?,
    val days: Int,
    /** Längste Reihe von Tagen mit Musik */
    val streak: Int,
    val topSongs: List<SongStat>,
    /** Wochentag mit den meisten Wiedergaben des Top-Songs */
    val topSongWeekday: Int,
    val topArtists: List<ArtistStat>,
    /** Zum ersten Mal gehört (`null`: kein Vergleich möglich) */
    val newArtists: List<ArtistStat>?,
    /** Sekunden je Stunde und je Wochentag (Ortszeit) */
    val hours: LongArray,
    val weekdays: LongArray,
    val moment: Moment?,
    /** Hörzeit je Quelle, größte zuerst */
    val sources: List<Pair<String, Long>>,
) {
    val minutes get() = seconds / 60
    val peakHour = hours.indices.maxBy { hours[it] }
    val peakDay = weekdays.indices.maxBy { weekdays[it] }
    val listenerType = ListenerType.of(hours)

    /** Veränderung zur Hörzeit davor in Prozent */
    val changePercent: Long? get() = previousSeconds?.takeIf { it > 0 }?.let { p ->
        val x = (seconds.toDouble() - p) * 100 / p
        if (x < 0) -(-x).roundToLong() else x.roundToLong()
    }

    val severalSources get() = sources.count { it.second > 0 } > 1

    companion object {
        /** [plays]: die ganze Hörstatistik, auch vor dem Zeitraum. `null`, wenn im Zeitraum nichts gehört wurde. */
        fun compute(plays: List<Play>, period: Period, offset: Long): Stats? {
            val inside = plays.filter { it.t >= period.since && it.t < period.until }
            if (inside.isEmpty()) return null
            val hours = LongArray(24)
            val weekdays = LongArray(7)
            val perDay = HashMap<Pair<String, Long>, Int>()
            for (p in inside) {
                val day = localDay(p.t, offset)
                hours[(Math.floorMod(p.t + offset, DAY) / 3_600_000).toInt()] += p.s
                weekdays[weekday(day)] += p.s
                perDay.merge(p.key to day, 1, Int::plus)
            }
            val topSongs = inside.groupBy { it.key }.values.map { list -> SongStat(list[0], list.size, list.sumOf { it.s }) }
                .sortedWith(compareByDescending<SongStat> { it.plays }.thenByDescending { it.seconds }.thenBy { it.play.title }.thenBy { it.play.key })
            val art = HashMap<String, String?>()
            for (song in topSongs) art.compute(song.play.mainArtist.lowercase()) { _, known -> known ?: song.play.art }
            val topArtists = inside.filter { it.mainArtist.isNotEmpty() }.groupBy { it.mainArtist.lowercase() }
                .map { (key, list) -> ArtistStat(list[0].mainArtist, list.sumOf { it.s }, list.distinctBy { it.key }.size, art[key]) }
                .sortedWith(compareByDescending<ArtistStat> { it.seconds }.thenBy { it.name })

            val topKey = topSongs[0].play.key
            val topDays = IntArray(7)
            inside.filter { it.key == topKey }.forEach { topDays[weekday(localDay(it.t, offset))]++ }

            val known = plays.filter { it.t < period.since }.mapTo(HashSet()) { it.mainArtist.lowercase() }
            var streak = 0
            var run = 0
            val days = perDay.keys.map { it.second }.distinct().sorted()
            days.forEachIndexed { i, d ->
                run = if (i > 0 && d == days[i - 1] + 1) run + 1 else 1
                streak = maxOf(streak, run)
            }
            return Stats(
                seconds = inside.sumOf { it.s },
                previousSeconds = period.previous?.let { (from, to) -> plays.sumOf { if (it.t in from until to) it.s else 0 } },
                days = days.size,
                streak = streak,
                topSongs = topSongs,
                topSongWeekday = topDays.indices.maxBy { topDays[it] },
                topArtists = topArtists,
                newArtists = if (period.since > 0 && known.isNotEmpty()) topArtists.filter { it.name.lowercase() !in known } else null,
                hours = hours,
                weekdays = weekdays,
                moment = moment(plays, topSongs, perDay, period),
                sources = inside.groupBy { it.src }.map { (src, list) -> src to list.sumOf { it.s } }
                    .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first }),
            )
        }

        /** Ohrwurm (mindestens 3× an einem Tag), sonst Comeback, sonst ein kleinerer Ohrwurm (2×) */
        private fun moment(plays: List<Play>, top: List<SongStat>, perDay: Map<Pair<String, Long>, Int>, period: Period): Moment? {
            val songs = top.associateBy { it.play.key }
            // Meiste Wiedergaben, dann der frühere Tag, dann der kleinere Schlüssel
            val (best, count) = perDay.entries.minWith(
                compareByDescending<Map.Entry<Pair<String, Long>, Int>> { it.value }.thenBy { it.key.second }.thenBy { it.key.first },
            )
            val earworm = Moment.Earworm(songs.getValue(best.first).play, count, best.second)
            if (count >= 3) return earworm
            val times = plays.filter { it.t < period.until }.groupBy({ it.key }, { it.t })
            val comeback = top.map { song ->
                val list = times[song.play.key].orEmpty().sorted()
                song to (list.zipWithNext { a, b -> if (b >= period.since) b - a else 0 }.maxOrNull() ?: 0)
            }.maxBy { it.second }
            if (comeback.second >= COMEBACK_GAP) return Moment.Comeback(comeback.first.play, comeback.second / DAY, comeback.first.plays)
            return earworm.takeIf { count >= 2 }
        }
    }
}

/**
 * Hintergrundfarbe aus einem Cover ([pixels]: ARGB): kräftigster Farbton, so dunkel, dass weiße
 * Schrift lesbar bleibt. `null` bei Schwarzweiß.
 */
fun coverColor(pixels: IntArray): Int? {
    val bins = Array(24) { DoubleArray(4) }
    var any = false
    for (px in pixels) {
        if (px ushr 24 < 128) continue
        val c = doubleArrayOf((px shr 16 and 255) / 255.0, (px shr 8 and 255) / 255.0, (px and 255) / 255.0)
        val (h, s, v) = hsv(c[0], c[1], c[2])
        // Fast Grau, Schwarz oder Weiß zählt kaum
        val weight = s * s * v + 0.01
        val bin = bins[(h / 15).toInt().coerceAtMost(23)]
        for (i in 0..2) bin[i] += c[i] * weight
        bin[3] += weight
        any = true
    }
    if (!any) return null
    val best = bins.maxBy { it[3] }
    val (h, s, _) = hsv(best[0] / best[3], best[1] / best[3], best[2] / best[3])
    if (s < 0.15) return null
    val v = 0.42
    val c = v * s.coerceAtMost(0.85)
    val x = c * (1 - kotlin.math.abs((h / 60).mod(2.0) - 1))
    val (r, g, b) = when ((h / 60).toInt()) {
        0 -> Triple(c, x, 0.0)
        1 -> Triple(x, c, 0.0)
        2 -> Triple(0.0, c, x)
        3 -> Triple(0.0, x, c)
        4 -> Triple(x, 0.0, c)
        else -> Triple(c, 0.0, x)
    }
    fun part(value: Double) = ((value + v - c) * 255).roundToInt()
    return (255 shl 24) or (part(r) shl 16) or (part(g) shl 8) or part(b)
}

private fun hsv(r: Double, g: Double, b: Double): Triple<Double, Double, Double> {
    val max = maxOf(r, g, b)
    val d = max - minOf(r, g, b)
    val h = when {
        d == 0.0 -> 0.0
        max == r -> 60 * ((g - b) / d).mod(6.0)
        max == g -> 60 * ((b - r) / d + 2)
        else -> 60 * ((r - g) / d + 4)
    }
    return Triple(h, if (max == 0.0) 0.0 else d / max, max)
}
