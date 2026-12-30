package app.wavely.android.feature.sync

import app.wavely.android.account.Account
import app.wavely.android.account.Doc
import app.wavely.android.account.Filter
import app.wavely.android.account.FirestoreValue
import app.wavely.android.account.Session
import app.wavely.android.account.Write
import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.History
import app.wavely.android.core.store.HistoryEntry
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.Play
import app.wavely.android.core.store.PlayLog
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.store.fnvHash
import app.wavely.android.core.str
import app.wavely.android.feature.points.Entry
import app.wavely.android.feature.points.Points
import app.wavely.android.feature.points.Week
import app.wavely.android.feature.points.scoreData
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** Bis wohin eine Sammlung schon geholt ist */
@Serializable
data class Cursor(
    /** Neueste gesehene Serverzeit, genau wie vom Server (nicht die Uhr des Handys: die kann falsch gehen) */
    val last: String = "",
    /**
     * Beim letzten Mal kam etwas von einem anderen Gerät: einmal mit Überlappung nachsehen, falls ein anderes Gerät
     * im selben Moment geschrieben hat
     */
    val again: Boolean = false,
)

/** `sync.json`: Stand des Abgleichs auf diesem Gerät */
@Serializable
data class SyncState(
    /** Konto, zu dem der Stand gehört */
    val uid: String = "",
    /** Hörstatistik einmal ganz abgeglichen */
    val playsDone: Boolean = false,
    /** So viele Einträge der Hörstatistik sind erledigt … */
    val lines: Int = 0,
    /** … und diese danach kamen aus der Cloud, müssen also nicht hoch */
    val skip: Set<String> = emptySet(),
    val plays: Cursor = Cursor(),
    val points: Cursor = Cursor(),
    val settings: SettingsSync = SettingsSync(),
    /** Zuletzt geschriebener Punktestand für Freunde (ohne Zeit) */
    val score: JsonObject? = null,
    /** `syncedAt` des Songs, nach dem zuletzt gefragt wurde */
    val asked: String = "",
    /** Letzter gelungener Abgleich (Unix-Millisekunden) */
    val at: Long = 0,
)

data class SyncStatus(val running: Boolean = false, /** Letzter gelungener Abgleich */ val at: Long = 0, val problem: Cause? = null)

/**
 * Abgleich zwischen Geräten nach `docs/geraete-abgleich.md`: Hörstatistik, Punkte, Einstellungen und
 * Wochen-Challenges. Jeder Teil läuft für sich, ein Fehler hält die anderen nicht auf; was nicht
 * geklappt hat, bleibt vorgemerkt.
 */
class CloudSync(
    private val files: JsonFiles,
    private val account: Account,
    private val settings: SettingsStore,
    private val plays: PlayLog,
    private val history: History,
    private val points: Points,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val cloud get() = account.firestore
    private val running = Mutex()

    @Volatile
    private var state = files.read<SyncState>(FILE) ?: SyncState()
    private val _status = MutableStateFlow(SyncStatus(at = state.at))
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Hörstatistik beim letzten Hochladen, Challenges und Zeitpunkt beim letzten Nachsehen (nur bis zum Beenden der App) */
    private var uploadedVersion = -1
    private var sentWeek: Week? = null
    private var looked = 0L

    @Synchronized
    private fun save(change: (SyncState) -> SyncState) {
        val next = change(state)
        if (next == state) return
        state = next
        files.write(FILE, next)
    }

    /** Vor dem ersten Abgleich ist nicht bekannt, was auf anderen Geräten schon gehört wurde */
    fun knowsPlays(uid: String) = state.uid == uid && state.playsDone

    /** Kennt der Abgleich dieses Konto schon? Erst dann lässt sich merken, wonach gefragt wurde. */
    fun ready(uid: String) = state.uid == uid

    /** `true`, wenn nach diesem Stand noch nicht gefragt wurde */
    fun ask(uid: String, syncedAt: String): Boolean {
        if (state.uid != uid || state.asked == syncedAt) return false
        save { it.copy(asked = syncedAt) }
        return true
    }

    /** Einstellungen, die alle Geräte teilen; der Wert aus der Datei, auch wenn die App ihn nicht kennt */
    private fun shared(): Map<String, JsonElement> {
        val all = AppJson.encodeToJsonElement(settings.value) as JsonObject
        return SHARED_SETTINGS.mapNotNull { key -> (settings.rawValue(key) ?: all[key])?.let { key to it } }.toMap()
    }

    /** Gleich merken, wann etwas geändert wurde: Das zählt auch, wenn gerade kein Internet da ist */
    fun noteSettings(at: Long) {
        if (account.session.value?.uid == state.uid) save { it.copy(settings = it.settings.note(shared(), at)) }
    }

    /** Alles abgleichen. [force]: auch Einstellungen und Challenges sofort ansehen (sonst alle paar Minuten) */
    suspend fun run(force: Boolean = false) = running.withLock {
        val session = account.session.value ?: return@withLock
        _status.update { it.copy(running = true) }
        val problem = try {
            withContext(io) { all(session, force) }
        } finally {
            _status.update { it.copy(running = false) }
        }
        if (problem == null) save { it.copy(at = clock()) }
        _status.value = SyncStatus(at = state.at, problem = problem?.let(Problem::classify))
    }

    private suspend fun all(session: Session, force: Boolean): Throwable? {
        if (state.uid != session.uid) {
            points.forgetSynced()
            save { SyncState(uid = session.uid) }
            uploadedVersion = -1
            sentWeek = null
            looked = 0
        }
        save { it.copy(settings = it.settings.note(shared(), clock())) }
        val steps = mutableListOf<suspend () -> Unit>({ syncPlays(session) }, { syncPoints(session) })
        val pending = state.settings.pending.isNotEmpty() || (points.on && points.week() != sentWeek)
        if (force || pending || clock() - looked !in 0 until LOOK_EVERY) {
            steps += { syncSettings(session) }
            steps += { syncChallenges(session); looked = clock() }
        }
        var problem: Throwable? = null
        for (step in steps) {
            try {
                step()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = problem ?: e
                // Ohne Internet braucht es der Rest nicht zu versuchen
                if (Problem.classify(e) == Cause.OFFLINE) break
            }
        }
        return problem
    }

    /** Inzwischen abgemeldet oder ein anderes Konto? Dann nichts mehr übernehmen. */
    private fun check(session: Session) {
        if (account.session.value?.uid != session.uid) throw WavelyException(Cause.LOGIN_EXPIRED, "Abgemeldet")
    }

    /** Alles Neue einer Sammlung, nach Serverzeit sortiert */
    private suspend fun fetch(session: Session, collection: String, field: String, cursor: Cursor): Pair<List<Doc>, Cursor> {
        val out = LinkedHashMap<String, Doc>()
        val before = FirestoreValue.millis(cursor.last)
        var filter = when {
            before == null -> null
            cursor.again -> Filter.after(field, before - OVERLAP)
            else -> Filter(field, "GREATER_THAN", raw(cursor.last))
        }
        while (true) {
            val page = cloud.query(collection, listOfNotNull(filter), "users/${session.uid}", orderBy = field, limit = PAGE)
            val fresh = page.filter { it.id !in out }
            fresh.associateByTo(out) { it.id }
            val end = page.lastOrNull()?.data.str(field)
            if (page.size < PAGE || fresh.isEmpty() || end == null) break
            // Einträge aus demselben Hochladen haben dieselbe Zeit
            filter = Filter(field, "GREATER_THAN_OR_EQUAL", raw(end))
        }
        fun time(text: String?) = text?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val since = time(cursor.last) ?: Instant.MIN
        val new = out.values.filter { d -> time(d.data.str(field))?.let { it > since } == true }
        val last = new.mapNotNull { it.data.str(field) }.maxByOrNull { Instant.parse(it) } ?: cursor.last
        return out.values.toList() to Cursor(last, again = new.any { it.data.str("dev") != session.device })
    }

    private fun raw(time: String) = buildJsonObject { put("timestampValue", time) }

    // --- Hörstatistik --------------------------------------------------------------------

    private suspend fun syncPlays(session: Session) {
        if (!state.playsDone) return firstPlays(session)
        val version = plays.version.value
        if (version != uploadedVersion) {
            val all = plays.load()
            upload(session, all.drop(state.lines).filter { it.playKey !in state.skip })
            save { it.copy(lines = all.size, skip = emptySet()) }
            uploadedVersion = version
        }
        val (docs, cursor) = fetch(session, "plays", "at", state.plays)
        check(session)
        take(docs.filter { it.data.str("dev") != session.device }.map { Play.parse(it.data) })
        save { it.copy(plays = cursor) }
    }

    /** Erster Abgleich: erst alles holen, dann nur hochladen, was dort fehlt */
    private suspend fun firstPlays(session: Session) {
        val (docs, cursor) = fetch(session, "plays", "at", Cursor())
        check(session)
        val mine = plays.load()
        val myKeys = mine.mapTo(HashSet()) { it.playKey }
        // Eigene Dateien stehen dort mit verkürzter ID: Dokument-ID und berechneter Schlüssel sind dann verschieden
        val foreign = docs.filter { it.id !in myKeys }.map { Play.parse(it.data) }
        val there = docs.mapTo(HashSet()) { it.id }.apply { foreign.mapTo(this) { it.playKey } }
        take(foreign)
        points.hold = false
        upload(session, mine.filter { it.playKey !in there })
        save { s -> s.copy(playsDone = true, lines = mine.size, plays = cursor) }
    }

    private suspend fun take(foreign: List<Play>) {
        if (foreign.isEmpty()) return
        // Erst merken, dann anhängen: Bricht die App dazwischen ab, wird höchstens einmal zu viel nachgesehen
        save { s -> s.copy(skip = s.skip + foreign.map { it.playKey }) }
        val fresh = plays.append(foreign)
        if (fresh.isEmpty()) return
        history.merge(fresh.map { HistoryEntry(it.toTrack(), it.t) })
        points.playsArrived()
    }

    private suspend fun upload(session: Session, list: List<Play>) = cloud.commit(
        list.map { p ->
            // Pfade eigener Dateien bleiben privat
            val id = if (p.src == Track.LOCAL) fnvHash(p.id) else p.id
            val data = JsonObject(p.toJson() + mapOf("id" to JsonPrimitive(id), "dev" to JsonPrimitive(session.device)))
            Write.set("users/${session.uid}/plays/${p.playKey}", data).serverTime("at")
        },
    )

    // --- Punkte ----------------------------------------------------------------------------

    private suspend fun syncPoints(session: Session) {
        val score = "scores/${session.uid}"
        if (!points.on) {
            // Ausgeschaltet: Freunde sehen keinen (alten) Stand mehr
            if (state.score != null) {
                cloud.commit(Write.delete(score))
                save { it.copy(score = null) }
            }
            return
        }
        // Erst holen: Hat ein anderes Gerät denselben Song früher gebucht, gilt dessen Buchung
        val (docs, cursor) = fetch(session, "points", "syncedAt", state.points)
        check(session)
        points.merge(docs.mapNotNull { d -> runCatching { AppJson.decodeFromJsonElement<Entry>(d.data) }.getOrNull() })
        save { it.copy(points = cursor) }
        val pending = points.unsynced()
        cloud.commit(
            pending.map { e ->
                val entry = if (e.dev.isEmpty()) e.copy(dev = session.device) else e
                Write.set("users/${session.uid}/points/${e.id}", AppJson.encodeToJsonElement(entry) as JsonObject).serverTime("syncedAt")
            },
        )
        points.markSynced(pending.map { it.id })

        val data = scoreData(session.name, points.summary(), clock())
        val content = JsonObject(data - "at")
        if (content != state.score) {
            cloud.commit(Write.set(score, data))
            save { it.copy(score = content) }
        }
    }

    // --- Einstellungen ----------------------------------------------------------------------

    private suspend fun syncSettings(session: Session) {
        val path = "users/${session.uid}/state/settings"
        val doc = cloud.get(path)
        check(session)
        lateinit var apply: Map<String, JsonElement>
        // Änderungen von eben (während der Anfrage) erst vormerken, sonst gingen sie verloren
        save { s -> s.settings.note(shared(), clock()).merge(shared(), doc, clock()).let { (next, values) -> apply = values; s.copy(settings = next) } }
        if (apply.isNotEmpty()) settings.applyRemote(apply)
        val sent = state.settings
        if (sent.pending.isEmpty()) return
        cloud.commit(sent.upload(path, session.device))
        save { it.copy(settings = it.settings.uploaded(sent)) }
    }

    // --- Wochen-Challenges --------------------------------------------------------------------

    private suspend fun syncChallenges(session: Session) {
        if (!points.on) return
        val mine = points.week()
        val path = "users/${session.uid}/state/challenges-${mine.weekKey}"
        var doc = cloud.get(path)
        if (doc == null) {
            try {
                cloud.commit(Write.set(path, AppJson.encodeToJsonElement(mine) as JsonObject).onlyIfExists(false).serverTime("syncedAt"))
                sentWeek = mine
                return
            } catch (e: WavelyException) {
                // Ein anderes Gerät war schneller: Dessen Auswahl gilt
                doc = cloud.get(path) ?: throw e
            }
        }
        check(session)
        val there = AppJson.decodeFromJsonElement<Week>(doc)
        val missing = mine.progress.mapValues { (kind, keys) -> keys - there.progress[kind].orEmpty().toSet() }.filterValues { it.isNotEmpty() }
        points.takeWeek(there.copy(weekKey = mine.weekKey))
        if (missing.isNotEmpty()) {
            val write = missing.entries.fold(Write.merge(path, JsonObject(emptyMap())).onlyIfExists(true)) { w, (kind, keys) ->
                w.appendMissing(Write.field("progress", kind), keys.map(::JsonPrimitive))
            }
            cloud.commit(write.serverTime("syncedAt"))
        }
        // Was während der Anfrage dazukam, geht beim nächsten Mal hoch
        sentWeek = there.copy(weekKey = mine.weekKey, chosen = there.chosen.ifEmpty { mine.chosen }).let { mine.copy(chosen = it.chosen).union(it.progress) }
    }

    private companion object {
        const val FILE = "sync.json"
        const val PAGE = 1000
        const val OVERLAP = 10_000L

        /** So oft wird nach Einstellungen und Challenges anderer Geräte gesehen */
        const val LOOK_EVERY = 4 * 60_000L
    }
}
