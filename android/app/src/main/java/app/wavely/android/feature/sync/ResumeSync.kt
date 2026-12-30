package app.wavely.android.feature.sync

import app.wavely.android.account.Account
import app.wavely.android.account.FirestoreValue
import app.wavely.android.account.Write
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import app.wavely.android.core.ui.formatTime
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.Repeat
import app.wavely.android.player.Resume
import kotlin.math.floor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** Zuletzt auf einem anderen Gerät gehört: „Am PC gehört: Not Afraid · 3:08“ */
class Offer(val text: String, val resume: Resume, /** Zeitpunkt vom Server, daran wird erkannt, ob schon gefragt wurde */ val syncedAt: String) {
    val track: Track get() = resume.queue[resume.index]

    companion object {
        private const val MAX_AGE = 14 * 24 * 3600_000L

        /** `null`, wenn es nichts zu fragen gibt: eigener Stand, zu alt oder unbrauchbar */
        fun of(doc: JsonObject?, device: String, now: Long): Offer? {
            val from = doc.str("device") ?: return null
            val syncedAt = doc.str("syncedAt") ?: return null
            val at = FirestoreValue.millis(syncedAt) ?: return null
            if (from == device || now - at > MAX_AGE) return null
            val queue = runCatching { AppJson.decodeFromString<List<Track>>(doc.str("queue")!!) }.getOrNull() ?: return null
            val index = doc.str("index")?.toDoubleOrNull()?.toInt() ?: return null
            val track = queue.getOrNull(index) ?: return null
            val position = (doc.str("position")?.toDoubleOrNull() ?: 0.0).coerceAtLeast(0.0)
            val repeat = when (doc.str("repeat")) {
                "all" -> Repeat.ALL
                "one" -> Repeat.ONE
                else -> Repeat.OFF
            }
            val place = if (doc.str("platform") == "android") "Am anderen Handy" else "Am PC"
            return Offer("$place gehört: ${track.title} · ${formatTime(position)}", Resume(queue, index, position, doc.str("shuffle") == "true", repeat), syncedAt)
        }
    }
}

/** „Weiterhören“: schreibt und liest `users/{uid}/state/resume` */
class ResumeSync(private val account: Account, private val deviceName: String, private val clock: () -> Long = System::currentTimeMillis) {
    private var song = ""
    private var sentAt = 0L

    /** Lief dieser Song hier wirklich (nicht nur wiederhergestellt)? */
    private var heard = false

    /** Beim Hören: `true`, wenn die Stelle jetzt hochgeladen werden soll – bei neuem Song und jede Minute */
    fun due(track: Track, position: Double): Boolean {
        val now = clock()
        if (position < 5 || account.session.value == null) return false
        if (heard && song == track.key && now - sentAt in 0 until EVERY) return false
        song = track.key
        sentAt = now
        heard = true
        return true
    }

    /** Pause: nur einmal die genaue Stelle, danach hört vielleicht das andere Gerät weiter */
    fun paused(track: Track?): Boolean = (heard && track?.key == song).also { if (it) heard = false }

    suspend fun upload(queue: PlayQueue, position: Double, playing: Boolean) {
        val session = account.session.value ?: return
        val (list, index) = cloudQueue(queue.tracks, queue.index) ?: return
        val data = buildJsonObject {
            put("device", session.device)
            put("deviceName", deviceName)
            put("platform", "android")
            put("track", AppJson.encodeToJsonElement(list[index]))
            put("position", floor(position))
            put("playing", playing)
            put("queue", AppJson.encodeToString(list))
            put("index", index)
            put("shuffle", queue.shuffle)
            put("repeat", AppJson.encodeToJsonElement(queue.repeat))
            put("updatedAt", clock())
        }
        account.firestore.commit(Write.set("users/${session.uid}/state/resume", data).serverTime("syncedAt"))
    }

    suspend fun offer(): Offer? {
        val session = account.session.value ?: return null
        return Offer.of(account.firestore.get("users/${session.uid}/state/resume"), session.device, clock())
    }

    companion object {
        private const val EVERY = 60_000L
        private const val MAX = 100

        /** Ohne eigene Dateien, höchstens 100 Songs rund um den laufenden; `null`, wenn der selbst eine eigene Datei ist */
        fun cloudQueue(tracks: List<Track>, index: Int): Pair<List<Track>, Int>? {
            val current = tracks.getOrNull(index)?.takeIf { it.source != Track.LOCAL } ?: return null
            fun List<Track>.shareable() = filter { it.source != Track.LOCAL }
            val before = tracks.take(index).shareable().takeLast(MAX / 5)
            val after = tracks.drop(index + 1).shareable().take(MAX - 1 - before.size)
            // Speicherorte heruntergeladener Songs gelten nur hier
            return (before + current + after).map { it.copy(path = null) } to before.size
        }
    }
}
