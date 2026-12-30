package app.wavely.android.feature.points

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.Play
import app.wavely.android.core.store.fnvHash
import app.wavely.android.feature.recap.DAY
import app.wavely.android.feature.recap.localDay
import app.wavely.android.feature.recap.weekday
import java.time.LocalDate
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Punkteregeln wie in `native/src/points.rs`. Beide Geräte führen dieselbe Buchungsliste: Beträge,
// Grenzen und IDs müssen gleich bleiben.

/** Grund: Song zum ersten Mal gehört */
const val NEW_SONG = "new_song"
const val NEW_SONG_POINTS = 10L

/** So lange muss ein neuer Song gehört werden; kürzere Songs bringen nichts (Sekunden) */
private const val MIN_SECONDS = 30.0

/** Höchstens so viele neue Songs am Tag bringen Punkte */
const val DAILY_NEW_SONGS = 100

/** Höchstwerte, die die Datenbank für den Punktestand annimmt */
const val MAX_WEEK = DAILY_NEW_SONGS * NEW_SONG_POINTS * 7 + MAX_BONUS_WEEK
const val MAX_MONTH = 31 * DAILY_NEW_SONGS * NEW_SONG_POINTS + 6 * MAX_BONUS_WEEK

/** Eine Buchung, positiv = bekommen, negativ = ausgegeben */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Entry(
    val id: String = "",
    val reason: String = "",
    val amount: Long = 0,
    /** Unix-Millisekunden */
    val at: Long = 0,
    /** Bezug, z. B. „youtube:dQw4w9WgXcQ“ (eigene Dateien nur als Hash) */
    @SerialName("ref") val reference: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val title: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val artist: String = "",
    /** Gerät, auf dem gebucht wurde */
    val dev: String = "",
)

/** Punkte dieser Woche, dieses Monats und insgesamt */
data class Summary(
    val week: Long,
    val month: Long,
    /** Insgesamt bekommen */
    val total: Long,
    /** Bekommen minus ausgegeben */
    val balance: Long,
    val songsWeek: Int,
    val songsTotal: Int,
    /** Montag dieser Woche (Tage seit 1970) */
    val weekKey: Long,
    /** Jahr * 100 + Monat */
    val monthKey: Long,
)

/** Die Buchungsliste (`points.json`). Nicht threadsicher, darum kümmert sich [Points]. */
class Ledger(saved: Saved = Saved()) {
    @Serializable
    data class Saved(
        /** Seit wann es Punkte gibt: Davor Gehörtes zählt als bekannt */
        val startedAt: Long = 0,
        val entries: List<Entry> = emptyList(),
        /** Schon in der Cloud (IDs) */
        val synced: Set<String> = emptySet(),
    )

    var startedAt = saved.startedAt
    private val byId = saved.entries.associateByTo(LinkedHashMap()) { it.id }
    private val synced = saved.synced.toMutableSet()

    val entries: List<Entry> get() = byId.values.sortedBy { it.at }
    fun save() = Saved(startedAt, entries, synced.toSet())

    operator fun contains(id: String) = id in byId

    /** Gutschreiben; `false`, wenn es die Buchung schon gibt */
    fun award(entry: Entry): Boolean {
        if (entry.amount <= 0 || entry.id in byId) return false
        byId[entry.id] = entry
        return true
    }

    /** Buchungen anderer Geräte übernehmen; bei gleicher ID gewinnt die frühere. `true`, wenn sich etwas geändert hat. */
    fun merge(remote: List<Entry>): Boolean {
        var changed = false
        for (r in remote) {
            if (r.id.isEmpty()) continue
            val mine = byId[r.id]
            if (mine == null || r.at < mine.at) {
                byId[r.id] = r
                changed = true
            }
            // Ist die eigene Buchung früher, muss sie noch hoch
            if (mine != null && mine.at < r.at) synced -= r.id else synced += r.id
        }
        return changed
    }

    fun unsynced(): List<Entry> = entries.filter { it.id !in synced }
    fun markSynced(ids: Collection<String>) = synced.addAll(ids)
    fun forgetSynced() = synced.clear()

    fun count(reason: String, since: Long, until: Long = Long.MAX_VALUE) = byId.values.count { it.reason == reason && it.at >= since && it.at < until }

    fun earned(since: Long, until: Long = Long.MAX_VALUE, reason: String? = null) =
        byId.values.sumOf { if (it.amount > 0 && it.at >= since && it.at < until && (reason == null || it.reason == reason)) it.amount else 0 }

    fun summary(now: Long, offset: Long): Summary {
        val (week, weekKey) = weekStart(now, offset)
        val (month, monthKey) = monthStart(now, offset)
        return Summary(earned(week), earned(month), earned(0), byId.values.sumOf { it.amount }, count(NEW_SONG, week), count(NEW_SONG, 0), weekKey, monthKey)
    }
}

private fun dayStart(day: Long, offset: Long) = (day * DAY - offset).coerceAtLeast(0)

/** Beginn der Woche (Montag 0 Uhr Ortszeit) und ihr Schlüssel */
fun weekStart(now: Long, offset: Long): Pair<Long, Long> {
    val today = localDay(now, offset)
    val monday = today - weekday(today)
    return dayStart(monday, offset) to monday
}

/** Beginn des Monats und sein Schlüssel */
fun monthStart(now: Long, offset: Long): Pair<Long, Long> {
    val date = LocalDate.ofEpochDay(localDay(now, offset))
    return dayStart(date.withDayOfMonth(1).toEpochDay(), offset) to date.year * 100L + date.monthValue
}

fun todayStart(now: Long, offset: Long) = dayStart(localDay(now, offset), offset)

/** So lange muss ein Song dieser Länge gehört werden (0 = Länge unbekannt); `null`: bringt nie Punkte */
fun threshold(length: Double): Double? = when {
    length <= 0 -> MIN_SECONDS
    length < MIN_SECONDS -> null
    else -> (length / 2).coerceAtMost(MIN_SECONDS)
}

/** Schon einmal gehörte Songs */
class Known(plays: List<Play>, now: Long, offset: Long) {
    private val keys = HashSet<String>()
    private val byTitle = HashMap<String, MutableList<SongKey>>()

    /** Wiedergaben je Hauptkünstler vor dieser Woche */
    private val artists = HashMap<String, Int>()
    val week: Long

    init {
        val (since, key) = weekStart(now, offset)
        week = key
        for (p in plays) {
            val artist = add(p.toTrack()).mainArtist
            if (p.t < since && !artist.isNullOrEmpty()) artists.merge(artist, 1, Int::plus)
        }
    }

    fun add(track: Track): SongKey {
        val key = SongKey.of(track)
        keys += track.key
        if (key.title.isNotEmpty()) byTitle.getOrPut(key.title) { mutableListOf() }.let { if (key !in it) it += key }
        return key
    }

    /** Künstler vor dieser Woche kaum gehört? */
    fun rareArtist(track: Track): Boolean {
        val artist = SongKey.of(track).mainArtist
        return !artist.isNullOrEmpty() && (artists[artist] ?: 0) <= RARE_MAX_PLAYS
    }

    operator fun contains(track: Track): Boolean {
        if (track.key in keys) return true
        val key = SongKey.of(track)
        return byTitle[key.title]?.any { it.matches(key) } == true
    }
}

enum class Check { AWARD, KNOWN, /** Neu, aber das Tageslimit ist erreicht */ LIMIT, /** Kein Titel */ UNKNOWN }

/** Gehörten Song prüfen und buchen; gilt danach in jedem Fall als bekannt */
fun checkSong(ledger: Ledger, known: Known, track: Track, now: Long, offset: Long, device: String): Check {
    val id = songId(track) ?: return Check.UNKNOWN
    val new = id !in ledger && track !in known
    known.add(track)
    if (!new) return Check.KNOWN
    if (ledger.count(NEW_SONG, todayStart(now, offset)) >= DAILY_NEW_SONGS) return Check.LIMIT
    // Pfade eigener Dateien bleiben privat: Die Buchung kommt in die Cloud
    val reference = if (track.source == Track.LOCAL) "local:${fnvHash(track.id)}" else track.key
    val artist = track.artists.firstOrNull()?.name ?: track.artist.orEmpty().substringBefore(',').trim()
    ledger.award(Entry(id, NEW_SONG, NEW_SONG_POINTS, now, reference, track.title.cut(120), artist.cut(120), device))
    return Check.AWARD
}

/** Höchstens [n] Zeichen, ohne ein Emoji zu zerschneiden */
internal fun String.cut(n: Int): String = if (codePointCount(0, length) <= n) this else substring(0, offsetByCodePoints(0, n))
