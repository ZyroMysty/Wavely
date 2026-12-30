package app.wavely.android.core.store

import app.wavely.android.core.model.Track
import app.wavely.android.core.str
import java.io.File
import java.io.IOException
import kotlin.math.roundToLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Ein gehörter Song, eine Zeile in `stats/plays.jsonl` (gleiche Felder wie `stats_flush` in `native/src/main.rs`) */
data class Play(
    /** Beginn (Unix-Millisekunden) */
    val t: Long,
    /** Gehörte Sekunden */
    val s: Long,
    val src: String,
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String? = null,
    val art: String? = null,
    /** Länge des Songs in Sekunden */
    val d: Double = 0.0,
) {
    /** „quelle:id“ wie [Track.key] */
    val key: String get() = "$src:$id"

    /** Eindeutig je Hören, ID in der Cloud (`play_key` in `native/src/account.rs`) */
    val playKey: String get() = "${t}_${fnvHash(key)}"

    /** Erster Künstler („A, B“ zählt für A) */
    val mainArtist: String get() = artist.substringBefore(',').trim()

    fun toTrack() = Track(
        source = src, id = id, title = title, artist = artist.ifEmpty { null }, album = album,
        duration = d, artworkUrl = art, path = id.takeIf { src == Track.LOCAL },
    )

    fun toJson(): JsonObject = buildJsonObject {
        put("t", t)
        put("s", s)
        put("d", d.roundToLong())
        put("src", src)
        put("id", id)
        put("title", title)
        put("artist", artist.ifEmpty { null })
        put("album", album)
        put("art", art)
    }

    companion object {
        /** So lange muss ein Song gehört werden, damit er zählt (Sekunden) */
        const val MIN_SECONDS = 10.0

        /** `null`, wenn der Song zu kurz gehört wurde */
        fun of(track: Track, startedAt: Long, listened: Double): Play? = if (listened < MIN_SECONDS) null else Play(
            startedAt, listened.roundToLong(), track.source, track.id, track.title,
            track.artist.orEmpty(), track.album, track.artworkUrl, track.duration.roundToLong().toDouble(),
        )

        fun parse(v: JsonObject) = Play(
            t = v.str("t")?.toDoubleOrNull()?.toLong() ?: 0,
            s = v.str("s")?.toDoubleOrNull()?.toLong() ?: 0,
            src = v.str("src") ?: Track.YOUTUBE,
            id = v.str("id").orEmpty(),
            title = v.str("title").orEmpty(),
            artist = v.str("artist").orEmpty(),
            album = v.str("album"),
            art = v.str("art"),
            d = v.str("d")?.toDoubleOrNull() ?: 0.0,
        )
    }
}

/**
 * Hörstatistik (`stats/plays.jsonl`, wie am PC): Grundlage für Rückblick, Punkte und Abgleich, auch
 * für Tagesmixe geeignet. Wird nur ergänzt. Nicht im UI-Thread lesen – die Datei kann groß werden.
 */
class PlayLog(files: JsonFiles) {
    private val file: File = files.file("stats/plays.jsonl")
    private val _version = MutableStateFlow(0)

    /** Zählt hoch, sobald etwas dazugekommen ist */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _heard = MutableSharedFlow<Play>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Auf diesem Gerät gehört (nicht das aus [append]) */
    val heard: SharedFlow<Play> = _heard.asSharedFlow()

    /** Alles seit [since] (Unix-Millisekunden), in der Reihenfolge der Datei. Kaputte Zeilen werden übersprungen. */
    @Synchronized
    fun load(since: Long = 0): List<Play> {
        if (!file.exists()) return emptyList()
        return file.useLines { lines ->
            lines.mapNotNull { line -> runCatching { Play.parse(AppJson.parseToJsonElement(line) as JsonObject) }.getOrNull() }
                .filter { it.t >= since }.toList()
        }
    }

    /** Hier gehörten Song anhängen; derselbe Eintrag zählt nur einmal */
    fun add(play: Play) {
        if (append(listOf(play)).isNotEmpty()) _heard.tryEmit(play)
    }

    /** Einträge anhängen (z. B. von anderen Geräten); liefert die, die noch nicht da waren */
    @Synchronized
    fun append(plays: List<Play>): List<Play> {
        if (plays.isEmpty()) return emptyList()
        val first = plays.minOf { it.t }
        val known = load(first).mapTo(HashSet()) { it.playKey }
        val fresh = plays.filter { known.add(it.playKey) }.sortedBy { it.t }
        if (fresh.isEmpty()) return fresh
        try {
            file.parentFile?.mkdirs()
            // Wurde das letzte Schreiben abgebrochen, fehlt das Zeilenende
            val gap = file.length() > 0 && file.inputStream().use { it.skip(file.length() - 1); it.read() } != '\n'.code
            file.appendText(fresh.joinToString("", if (gap) "\n" else "") { AppJson.encodeToString(JsonObject.serializer(), it.toJson()) + "\n" })
        } catch (_: IOException) {
            // Speicher voll o. Ä.
            return emptyList()
        }
        _version.update { it + 1 }
        return fresh
    }
}

/** Kurzer Hash (FNV-1a über UTF-16, zur Basis 36) – steckt in IDs in der Cloud, muss wie `fnv_hash` am PC bleiben */
fun fnvHash(text: String): String {
    var h = 0x811c9dc5.toInt()
    for (c in text) h = (h xor c.code) * 0x01000193
    return h.toUInt().toString(36)
}
