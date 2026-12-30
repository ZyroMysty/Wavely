package app.wavely.android.feature.points

import app.wavely.android.account.Session
import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.PlayLog
import app.wavely.android.core.store.Settings
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.store.fnvHash
import app.wavely.android.feature.recap.Discovered
import app.wavely.android.feature.recap.Period
import app.wavely.android.feature.recap.localDay
import app.wavely.android.feature.recap.localOffset
import app.wavely.android.player.PlayerEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Was die Oberfläche zeigt */
class PointsState(val summary: Summary, val challenges: List<ChallengeStatus>, /** Neueste zuerst */ val recent: List<Entry>, val startedAt: Long)

/**
 * Punkte und Wochen-Challenges dieses Geräts (`points.json`, `challenges.json`). Alles läuft
 * nacheinander in einem eigenen Faden, die Oberfläche beobachtet [state].
 */
class Points(
    private val files: JsonFiles,
    private val plays: PlayLog,
    private val settings: SettingsStore,
    private val messages: Messages,
    private val session: () -> Session?,
    private val scope: CoroutineScope,
    io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Heard(val track: Track, val startedAt: Long, val at: Long, val together: Boolean)

    private val writer = io.limitedParallelism(1)
    private val ledger by lazy {
        val saved = files.read<Ledger.Saved>(LEDGER) ?: Ledger.Saved()
        Ledger(saved).also {
            if (saved.startedAt == 0L) {
                // Erster Start mit Punkten: nichts rückwirkend, alles bisher Gehörte gilt als bekannt
                it.startedAt = clock()
                files.write(LEDGER, it.save())
            }
        }
    }
    private var week = Week()
    private var known: Known? = null
    private var pointedAt = 0L
    private val waiting = mutableListOf<Heard>()

    private val _state = MutableStateFlow<PointsState?>(null)

    /** `null`, bis die Dateien gelesen sind */
    val state: StateFlow<PointsState?> = _state.asStateFlow()

    /** Wird gerade mit anderen zusammen gehört? Setzt „Gemeinsam hören“ (wie `together_with_others` am PC). */
    @Volatile
    var togetherWithOthers: () -> Boolean = { false }

    /**
     * Solange `true`, wird Gehörtes nur vorgemerkt: Vor dem ersten Abgleich weiß das Handy nicht, was
     * am PC schon alles gehört wurde, und würde dafür noch einmal Punkte geben.
     */
    @Volatile
    var hold = false
        set(value) {
            field = value
            if (!value) scope.launch(writer) { waiting.toList().also { waiting.clear() }.forEach(::process) }
        }

    val on get() = settings.value.moduleOn("points")

    /** Freundes-Challenges gibt es nur mit Konto und eingeschalteten Freunden */
    private val friends get() = session() != null && settings.value.moduleOn("friends")
    private val device get() = session()?.device.orEmpty()

    init {
        scope.launch(writer) {
            week = files.read<Week>(CHALLENGES) ?: Week()
            ledger
            publish()
        }
    }

    // --- Ereignisse ------------------------------------------------------------------

    fun handle(event: PlayerEvent) {
        if (event !is PlayerEvent.Progress || event.startedAt == pointedAt) return
        val min = threshold(if (event.duration > 0) event.duration else event.track.duration)
        if (min != null && event.listened < min) return
        pointedAt = event.startedAt
        if (min == null || !on) return
        val heard = Heard(event.track, event.startedAt, clock(), togetherWithOthers())
        scope.launch(writer) { if (hold) waiting += heard else process(heard) }
    }

    /** Ein Song wurde erfolgreich an einen Freund geschickt (Challenge „Schick einem Freund einen Song“) */
    fun songSent(friendUid: String, track: Track) = sent("$friendUid|${songId(track) ?: track.key}")

    /** Eine Playlist wurde erfolgreich an einen Freund geschickt */
    fun playlistSent(friendUid: String, name: String) = sent("$friendUid|playlist:${fnvHash(name)}")

    private fun sent(key: String) {
        if (on) scope.launch(writer) { record(listOf(Kind.SHARE to key), clock()) }
    }

    private fun process(heard: Heard) {
        val offset = localOffset(heard.at)
        val known = known?.takeIf { it.week == weekStart(heard.at, offset).second }
            ?: Known(plays.load().filter { it.t < heard.startedAt }, heard.at, offset).also { known = it }
        val rare = known.rareArtist(heard.track)
        val result = checkSong(ledger, known, heard.track, heard.at, offset, device)
        if (result == Check.AWARD) files.write(LEDGER, ledger.save())
        val id = songId(heard.track)
        record(
            buildList {
                add(Kind.DAYS to localDay(heard.at, offset).toString())
                if (id != null && rare) add(Kind.RARE_ARTISTS to id)
                if (id != null && heard.together) add(Kind.TOGETHER to id)
            },
            heard.at,
        )
    }

    private fun record(events: List<Pair<Kind, String>>, at: Long) {
        // Vorgemerktes aus der letzten Woche zählt für keine Challenge mehr
        if (weekStart(at, localOffset(at)).second == currentWeek().weekKey) setWeek(events.fold(week) { w, (kind, key) -> w.record(kind, key) })
        complete()
        publish()
    }

    private fun currentWeek(): Week {
        val now = clock()
        setWeek(week.at(now, localOffset(now), friends))
        return week
    }

    private fun setWeek(next: Week) {
        if (next == week) return
        week = next
        files.write(CHALLENGES, next)
    }

    /** Geschaffte Challenges gutschreiben */
    private fun complete() {
        if (!on) return
        val now = clock()
        val done = currentWeek().complete(ledger, now, localOffset(now), device)
        if (done.isEmpty()) return
        files.write(LEDGER, ledger.save())
        val bonus = done.sumOf { it.bonus }
        messages.show(if (done.size == 1) "Challenge geschafft: ${done[0].title} · +$bonus Punkte" else "${done.size} Challenges geschafft · +$bonus Punkte")
    }

    private fun publish() {
        val now = clock()
        val offset = localOffset(now)
        val entries = ledger.entries
        _state.value = PointsState(ledger.summary(now, offset), currentWeek().status(ledger, now, offset), entries.takeLast(30).asReversed(), startedAt(entries))
    }

    /** Buchungen vom PC können älter sein als die App hier */
    private fun startedAt(entries: List<Entry>) = minOf(ledger.startedAt, entries.firstOrNull()?.at ?: Long.MAX_VALUE)

    /** Neu rechnen, z. B. weil inzwischen eine neue Woche angefangen hat */
    fun refresh() {
        scope.launch(writer) { publish() }
    }

    // --- Für den Abgleich ---------------------------------------------------------------

    /** Es kamen gehörte Songs von anderen Geräten dazu: Die gelten jetzt auch hier als bekannt */
    suspend fun playsArrived() = withContext(writer) { known = null }

    suspend fun unsynced(): List<Entry> = withContext(writer) { ledger.unsynced() }

    suspend fun markSynced(ids: List<String>) = withContext(writer) {
        if (ledger.markSynced(ids)) files.write(LEDGER, ledger.save())
    }

    /** Anderes Konto: alles muss dort noch hin */
    suspend fun forgetSynced() = withContext(writer) {
        ledger.forgetSynced()
        files.write(LEDGER, ledger.save())
    }

    suspend fun merge(remote: List<Entry>) = withContext(writer) {
        if (remote.isEmpty()) return@withContext
        val changed = ledger.merge(remote)
        files.write(LEDGER, ledger.save())
        if (!changed) return@withContext
        // Neue Songs anderer Geräte zählen für „Entdecke … neue Songs“ mit
        complete()
        publish()
    }

    suspend fun summary(): Summary = withContext(writer) { clock().let { ledger.summary(it, localOffset(it)) } }

    suspend fun week(): Week = withContext(writer) { currentWeek() }

    /** Stand aus der Cloud: Die Auswahl dort gilt, der Fortschritt wird vereinigt */
    suspend fun takeWeek(cloud: Week) = withContext(writer) {
        val mine = currentWeek()
        // Inzwischen kann eine neue Woche angefangen haben
        if (mine.weekKey != cloud.weekKey) return@withContext
        setWeek(mine.copy(chosen = cloud.chosen.ifEmpty { mine.chosen }).union(cloud.progress))
        complete()
        publish()
    }

    /** Für die Punkte-Folie im Rückblick */
    suspend fun discovered(period: Period): Discovered? = withContext(writer) {
        if (!on) null
        else Discovered(ledger.count(NEW_SONG, period.since, period.until), ledger.earned(period.since, period.until, NEW_SONG), startedAt(ledger.entries))
    }

    private companion object {
        const val LEDGER = "points.json"
        const val CHALLENGES = "challenges.json"
    }
}

/** Funktion eingeschaltet (fehlt = an, wie am PC) */
internal fun Settings.moduleOn(id: String) = modules[id] ?: true
