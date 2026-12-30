package app.wavely.android.feature.together

import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.core.str
import app.wavely.android.feature.friends.bool
import app.wavely.android.feature.friends.num
import app.wavely.android.feature.friends.parseTrack
import app.wavely.android.feature.friends.trackJson
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Datenformat und Rechnungen genau wie in native/src/together.rs: Handy und PC sitzen im selben Raum.
//
//  rooms/{CODE}/host, hostName, perms, hostSeen   nur der Gastgeber
//  rooms/{CODE}/state   {track, key, index, playing, position, at, seq, loading}
//  rooms/{CODE}/queue   {start, items}            Ausschnitt der Warteschlange
//  rooms/{CODE}/members/{uid}                     {name, mode, lastSeen}, jedes Mitglied selbst
//  rooms/{CODE}/commands/{uid}/{id}               Wünsche der Mitglieder
//  clock/{uid}                                    Uhrzeitabgleich
//
// `at` ist Serverzeit. Play, Pause und Spulen plant der Gastgeber auf „jetzt + LEAD_MS“, alle führen
// es genau dann aus.

/** Vorlauf für gemeinsam geplante Befehle (Zeit, bis sie bei allen angekommen sind) */
const val LEAD_MS = 450L

/** Mitglied gilt nach so langer Funkstille als weg */
const val MEMBER_TIMEOUT_MS = 90_000L

/** Gastgeber gilt nach so langer Funkstille als weg (er meldet sich alle 30 s) */
const val HOST_TIMEOUT_MS = 150_000L

private const val QUEUE_BEFORE = 20
private const val QUEUE_WINDOW = 200

enum class Mode(val key: String) {
    /** Musik läuft auch auf diesem Gerät */
    LISTEN("listen"),

    /** Kein Ton hier, aber Song und Warteschlange sichtbar */
    REMOTE("remote");

    companion object {
        fun parse(key: String?) = if (key == REMOTE.key) REMOTE else LISTEN
    }
}

/** Was Mitglieder dürfen */
data class Perms(
    /** Songs zur Warteschlange hinzufügen */
    val add: Boolean = true,
    /** Play/Pause, Weiter, Spulen, Song in der Warteschlange antippen */
    val control: Boolean = false,
    /** Warteschlange ordnen und Songs entfernen */
    val order: Boolean = false,
) {
    fun toJson() = buildJsonObject {
        put("add", add)
        put("control", control)
        put("order", order)
    }

    companion object {
        fun parse(v: JsonElement?) = Perms().let { d ->
            Perms(
                if (v.at("add") == null) d.add else v.bool("add"),
                if (v.at("control") == null) d.control else v.bool("control"),
                if (v.at("order") == null) d.order else v.bool("order"),
            )
        }
    }
}

data class Member(val uid: String, val name: String, val mode: Mode, /** Serverzeit */ val lastSeen: Long)

fun parseMembers(v: JsonElement?): List<Member> = (v as? JsonObject).orEmpty().map { (uid, m) ->
    Member(uid, m.str("name") ?: "Jemand", Mode.parse(m.str("mode")), m.num("lastSeen")?.toLong() ?: 0)
}.sortedBy { it.name.lowercase() }

/** Stand des Gastgebers (`state`) */
data class HostState(
    val track: Track? = null,
    val index: Int? = null,
    val playing: Boolean = false,
    val loading: Boolean = false,
    /** Sekunden, gilt zum Zeitpunkt [at] (Serverzeit) */
    val position: Double = 0.0,
    val at: Long = 0,
    val seq: Long = 0,
) {
    val key: String get() = track?.key.orEmpty()

    /** Läuft wirklich gerade */
    val running get() = playing && !loading

    fun toJson() = buildJsonObject {
        put("track", track?.let(::trackJson) ?: JsonNull)
        put("key", key)
        put("index", index)
        put("playing", running)
        put("loading", loading)
        put("position", position)
        put("at", at)
        put("seq", seq)
    }

    /**
     * Stelle (s) zur Serverzeit [now]; ein geplanter Start läuft erst ab seinem Zeitpunkt.
     * [known] = wirkliche Länge laut Player, die Angabe am Song ist oft gerundet.
     */
    fun expected(now: Long, known: Double = 0.0): Double {
        val p = if (running && now > at) position + (now - at) / 1000.0 else position
        val duration = maxOf(track?.duration ?: 0.0, known)
        return (if (duration > 0) p.coerceAtMost(duration) else p).coerceAtLeast(0.0)
    }

    /** Muss der Gastgeber neu melden? [now] ist sein tatsächlicher Stand zur Serverzeit [time]. */
    fun outdated(now: HostState, time: Long, known: Double = 0.0): Boolean = when {
        key != now.key || index != now.index || loading != now.loading -> true
        now.loading -> false
        playing != now.playing -> true
        // Spielt: Abweichung melden (Netz hat gestockt); pausiert: anders gespult
        else -> abs(now.position - expected(time, known)) > if (now.playing) 0.35 else 0.5
    }

    companion object {
        fun parse(v: JsonElement?): HostState? = (v as? JsonObject)?.let {
            HostState(
                parseTrack(v.at("track")), v.num("index")?.toInt(), v.bool("playing"), v.bool("loading"),
                v.num("position") ?: 0.0, v.num("at")?.toLong() ?: 0, v.num("seq")?.toLong() ?: 0,
            )
        }
    }
}

sealed interface Correction {
    /** Tempo leicht ändern (1 = normal) */
    data class Rate(val rate: Float) : Correction

    /** Zu weit weg: springen */
    data object Seek : Correction
}

/** Wie nachführen bei [diff] = eigene Stelle − erwartete Stelle (s): voraus → langsamer, höchstens 5 % */
fun correction(diff: Double): Correction = when {
    abs(diff) > 1 -> Correction.Seek
    abs(diff) < 0.03 -> Correction.Rate(1f)
    else -> Correction.Rate((1 - (diff * 0.15).coerceIn(-0.05, 0.05)).toFloat())
}

/** Song für andere, lokale Pfade bleiben privat; der Schlüssel dazu ist „quelle:id“ */
fun sharedKey(t: Track): String = app.wavely.android.feature.friends.forFriend(t).key

/** Stelle eines Songs: zuerst die genannte, sonst der nächste Treffer (die Warteschlange hat sich verschoben) */
fun resolve(keys: List<String>, index: Int, key: String): Int? = when {
    key.isEmpty() -> index.takeIf { it in keys.indices }
    keys.getOrNull(index) == key -> index
    else -> keys.indices.filter { keys[it] == key }.minByOrNull { abs(it - index) }
}

/** Ausschnitt der Warteschlange für die Mitglieder */
fun queueWindow(size: Int, index: Int): IntRange {
    val start = (index - QUEUE_BEFORE).coerceIn(0, size)
    return start until (start + QUEUE_WINDOW).coerceAtMost(size)
}

fun queueJson(tracks: List<Track>, index: Int): JsonObject {
    val window = queueWindow(tracks.size, index)
    return buildJsonObject {
        put("start", window.first)
        put("items", JsonArray(tracks.slice(window).map(::trackJson)))
    }
}

/** Wunsch eines Mitglieds an den Gastgeber */
sealed interface Cmd {
    data object Play : Cmd
    data object Pause : Cmd
    data class Seek(val position: Double) : Cmd
    data object Next : Cmd
    data object Prev : Cmd
    data class Jump(val index: Int, val key: String) : Cmd
    data class Add(val tracks: List<Track>, val next: Boolean) : Cmd
    data class Move(val from: Int, val to: Int, val key: String) : Cmd
    data class Remove(val index: Int, val key: String) : Cmd
    data object Clear : Cmd

    fun toJson(): JsonObject = buildJsonObject {
        when (val c = this@Cmd) {
            Play -> put("type", "play")
            Pause -> put("type", "pause")
            Next -> put("type", "next")
            Prev -> put("type", "prev")
            Clear -> put("type", "clear")
            is Seek -> {
                put("type", "seek")
                put("position", c.position)
            }
            is Jump -> {
                put("type", "jump")
                put("index", c.index)
                put("key", c.key)
            }
            is Add -> {
                put("type", "add")
                put("tracks", JsonArray(c.tracks.map(::trackJson)))
                put("next", c.next)
            }
            is Move -> {
                put("type", "move")
                put("from", c.from)
                put("to", c.to)
                put("key", c.key)
            }
            is Remove -> {
                put("type", "remove")
                put("index", c.index)
                put("key", c.key)
            }
        }
    }

    fun allowed(p: Perms): Boolean = when (this) {
        Play, Pause, Next, Prev, is Seek, is Jump -> p.control
        is Add -> p.add
        is Move, is Remove, Clear -> p.order
    }

    companion object {
        /** `null` = unbrauchbar */
        fun parse(v: JsonElement): Cmd? {
            fun index(name: String) = v.num(name)?.takeIf { it >= 0 && it % 1 == 0.0 }?.toInt()
            val key = v.str("key").orEmpty()
            return when (v.str("type")) {
                "play" -> Play
                "pause" -> Pause
                "seek" -> v.num("position")?.takeIf { it.isFinite() && it >= 0 }?.let(::Seek)
                "next" -> Next
                "prev" -> Prev
                "jump" -> index("index")?.let { Jump(it, key) }
                "add" -> v.at("tracks").asList().mapNotNull(::parseTrack).take(100).ifEmpty { null }?.let { Add(it, v.bool("next")) }
                "move" -> index("from")?.let { from -> index("to")?.let { to -> Move(from, to, key) } }
                "remove" -> index("index")?.let { Remove(it, key) }
                "clear" -> Clear
                else -> null
            }
        }
    }
}

class IncomingCommand(val uid: String, val id: String, val data: JsonObject)

/** Befehle aus einem Ereignis auf `commands` (Pfad „/“, „/{uid}“ oder „/{uid}/{id}“) */
fun collectCommands(event: StreamEvent): List<IncomingCommand> {
    val (path, data) = when (event) {
        is StreamEvent.Put -> segments(event.path) to event.data
        is StreamEvent.Patch -> segments(event.path) to event.data
        else -> return emptyList()
    }
    fun one(uid: String, id: String, v: JsonElement) = listOfNotNull((v as? JsonObject)?.let { IncomingCommand(uid, id, it) })
    fun all(uid: String, v: JsonElement) = (v as? JsonObject).orEmpty().flatMap { (id, c) -> one(uid, id, c) }
    return when (path.size) {
        // Bei patch stehen Schlüssel auch als „uid/id“
        0 -> (data as? JsonObject).orEmpty().flatMap { (k, v) -> if ('/' in k) one(k.substringBefore('/'), k.substringAfter('/'), v) else all(k, v) }
        1 -> all(path[0], data)
        // patch innerhalb eines Befehls: nur vollständige nehmen
        2 -> if (event is StreamEvent.Put || data.at("type") is JsonPrimitive) one(path[0], path[1], data) else emptyList()
        else -> emptyList()
    }
}

/** „wavely://join/CODE“, „abc 234“ … → „ABC234“ */
fun roomCode(input: String): String = app.wavely.android.feature.friends.cleanCode(input.trim().removePrefix("wavely://join/"))
