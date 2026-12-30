package app.wavely.android.feature.friends

import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.security.SecureRandom
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

// Datenformate und Texte wie in native/src/friends.rs – Handy und PC lesen dieselben Dokumente.

/** Ohne 0/O und 1/I, damit sich Codes gut vorlesen lassen */
const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

/** So lange gilt jemand nach dem letzten Lebenszeichen als online */
const val ONLINE_MS = 15 * 60_000L

data class Friend(val uid: String, val name: String)

/** `activity/{uid}`: was jemand gerade hört */
data class Activity(
    val name: String = "",
    /** Letztes Lebenszeichen (ms) */
    val seen: Long = 0,
    val track: Track? = null,
    val playing: Boolean = false,
    /** Sekunden, galt zum Zeitpunkt [at] (ms) */
    val position: Double = 0.0,
    val at: Long = 0,
    /** Offener „Zusammen hören“-Raum */
    val room: String? = null,
) {
    fun online(now: Long) = now - seen < ONLINE_MS

    /** Wo die Person im Song gerade ist (Sekunden); kurz vor Schluss von vorn */
    fun livePosition(now: Long): Double {
        val at = position + if (playing) (now - at).coerceAtLeast(0) / 1000.0 else 0.0
        val duration = track?.duration ?: 0.0
        return if (duration > 0 && at > duration - 5) 0.0 else at.coerceAtLeast(0.0)
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("seen", seen)
        put("track", track?.let(::trackJson) ?: JsonNull)
        put("playing", playing)
        put("position", position)
        put("at", at)
        put("room", room)
    }

    companion object {
        fun parse(v: JsonElement) = Activity(
            v.str("name").orEmpty(), v.long("seen"), parseTrack(v.at("track")), v.bool("playing"),
            v.num("position") ?: 0.0, v.long("at"), v.str("room")?.ifEmpty { null },
        )
    }
}

class SharedList(val name: String, val tracks: List<Track>)

/** Eintrag in `inbox/` */
data class Message(
    val id: String,
    /** "request" | "song" | "playlist" | "invite" | "shared" */
    val kind: String,
    val from: String,
    val fromName: String = "Jemand",
    val to: String = "",
    /** Nur bei Anfragen: Name des Empfängers */
    val toName: String = "Jemand",
    val at: Long = 0,
    val track: Track? = null,
    val playlist: SharedList? = null,
    val room: String? = null,
    /** Einladung zu einer gemeinsamen Playlist: ID und Name */
    val shared: Pair<String, String>? = null,
) {
    companion object {
        fun parse(id: String, v: JsonElement) = Message(
            id = id,
            kind = v.str("kind").orEmpty(),
            from = v.str("from").orEmpty(),
            fromName = name(v.str("fromName")),
            to = v.str("to").orEmpty(),
            toName = name(v.str("toName")),
            at = v.long("at"),
            track = parseTrack(v.at("track")),
            playlist = (v.at("playlist") as? JsonObject)?.let { p -> SharedList(p.str("name").orEmpty(), p.list("tracks").mapNotNull(::parseTrack)) },
            room = v.str("room")?.ifEmpty { null },
            shared = v.str("shared", "id")?.ifEmpty { null }?.let { it to v.str("shared", "name").orEmpty() },
        )
    }
}

/** Punktestand aus `scores/{uid}` (`Score` in native/src/points.rs) */
data class Score(val name: String, val week: Long, val weekKey: Long, val total: Long) {
    /** Ein Stand aus einer früheren Woche zählt als 0 */
    fun weekPoints(key: Long) = if (weekKey == key) week else 0

    companion object {
        fun parse(v: JsonElement) = Score(v.str("name").orEmpty(), v.long("week"), v.long("weekKey"), v.long("total"))
    }
}

data class Rank(val place: Int, val name: String, val points: Long, val me: Boolean)

/** Rangliste der Woche; gleich viele Punkte = gleicher Platz */
fun ranking(me: String, friends: List<Friend>, scores: Map<String, Score>, weekKey: Long): List<Rank> {
    val list = friends.filter { it.uid != me }.map { f ->
        val s = scores[f.uid]
        Rank(0, s?.name?.ifEmpty { null } ?: f.name, s?.weekPoints(weekKey) ?: 0, false)
    } + Rank(0, "Du", scores[me]?.weekPoints(weekKey) ?: 0, true)
    val sorted = list.sortedWith(compareByDescending<Rank> { it.points }.thenByDescending { it.me }.thenBy { it.name.lowercase() })
    return sorted.map { r -> r.copy(place = sorted.indexOfFirst { it.points == r.points } + 1) }
}

/** Montag dieser Woche in Tagen seit 1970 (Ortszeit) */
fun weekKey(today: LocalDate = LocalDate.now()): Long = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay()

fun newCode(length: Int): String = SecureRandom().let { r -> String(CharArray(length) { CODE_ALPHABET[r.nextInt(CODE_ALPHABET.length)] }) }

/** Eingabe → Code (groß, ohne Bindestrich und Leerzeichen) */
fun cleanCode(input: String): String = input.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

/** „ABCD-EFGH“ */
fun showCode(code: String): String = if (code.length == 8) "${code.take(4)}-${code.drop(4)}" else code

/** ID der Freundschaft: beide UIDs sortiert */
fun pairId(a: String, b: String): String = if (a < b) "${a}_$b" else "${b}_$a"

fun requestId(from: String, to: String): String = "req_${from}_$to"

/** Song für andere: lokale Pfade bleiben privat (die ID lokaler Songs ist der Dateipfad) */
fun forFriend(track: Track): Track =
    track.copy(path = null, id = if (track.source == Track.LOCAL && !track.id.startsWith("local-")) "local-${fnvHash(track.id)}" else track.id)

fun trackJson(track: Track): JsonElement = AppJson.encodeToJsonElement(Track.serializer(), forFriend(track))

/** Song von jemand anderem. Ein mitgeschickter Dateipfad gilt hier nie. */
fun parseTrack(v: JsonElement?): Track? =
    (v as? JsonObject)?.let { runCatching { AppJson.decodeFromJsonElement(Track.serializer(), it) }.getOrNull() }?.takeIf { it.id.isNotEmpty() }?.copy(path = null)

/** Kurze Prüfsumme wie `fnv_hash` in native/src/account.rs */
fun fnvHash(text: String): String {
    var h = 0x811c9dc5L
    for (c in text) h = ((h xor c.code.toLong()) * 0x01000193L) and 0xffffffffL
    return h.toString(36)
}

/** „vor 5 Min.“ */
fun ago(ms: Long, now: Long): String {
    val minutes = (now - ms).coerceAtLeast(0) / 60_000
    return when {
        minutes < 1 -> "gerade eben"
        minutes < 60 -> "vor $minutes Min."
        minutes < 1440 -> "vor ${minutes / 60} Std."
        minutes < 2880 -> "gestern"
        else -> "vor ${minutes / 1440} Tagen"
    }
}

fun songText(t: Track): String = if (t.artist.isNullOrEmpty()) t.title else "${t.title} – ${t.artist}"

/** Zeile unter dem Namen eines Freundes */
fun statusText(a: Activity?, now: Long): String {
    if (a == null || !a.online(now)) return "Offline"
    val room = if (a.room != null) " · Zusammen hören offen" else ""
    return when {
        a.track == null -> "Online$room"
        a.playing -> "Hört gerade: ${songText(a.track)}$room"
        else -> "Pausiert: ${songText(a.track)}$room"
    }
}

private fun name(v: String?) = if (v.isNullOrEmpty()) "Jemand" else v

internal fun JsonElement?.num(vararg path: Any): Double? = (at(*path) as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
internal fun JsonElement?.long(vararg path: Any): Long = num(*path)?.toLong()?.coerceAtLeast(0) ?: 0
internal fun JsonElement?.bool(vararg path: Any): Boolean = (at(*path) as? JsonPrimitive)?.booleanOrNull ?: false
