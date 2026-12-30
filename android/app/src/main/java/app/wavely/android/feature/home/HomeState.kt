package app.wavely.android.feature.home

import android.os.SystemClock
import android.util.Log
import app.wavely.android.AppGraph
import app.wavely.android.feature.playlists.playlists
import app.wavely.android.player.PlayContext
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Persönliche Abschnitte der Startseite. Zeigt sofort den gespeicherten Stand und erneuert ihn im Hintergrund. */
class HomeState(private val graph: AppGraph) {
    private val files get() = graph.files

    val recents = Recents(files, graph.scope, graph.player)

    private val _mixes = MutableStateFlow(files.read<DailyMixes>(MIXES) ?: DailyMixes())
    val mixes: StateFlow<DailyMixes> = _mixes.asStateFlow()
    private val _releases = MutableStateFlow(files.read<Releases>(RELEASES) ?: Releases())
    val releases: StateFlow<Releases> = _releases.asStateFlow()
    private val _auto = MutableStateFlow(files.read<SavedAuto>(AUTO) ?: SavedAuto())
    val auto: StateFlow<SavedAuto> = _auto.asStateFlow()

    private val mixing = Turn()
    private val searching = Turn()
    private var building: Job? = null
    private var mood: Job? = null

    fun start() = recents.start()

    /** Beim Anzeigen der Startseite: erneuern, was nicht mehr aktuell ist */
    fun refresh() {
        val s = graph.settings.value
        val today = LocalDate.now()
        if (s.homeMixes && !_mixes.value.isFor(today)) mixing.start("Tagesmixe") {
            buildMixes(own()) { graph.youtube.radio(it) }?.let { mixes ->
                _mixes.value = DailyMixes(today.toString(), mixes)
                onDisk { files.write(MIXES, _mixes.value) }
            }
        }
        if (s.homeReleases && _releases.value.due(System.currentTimeMillis())) searching.start("Neuerscheinungen") {
            val found = findReleases(_releases.value, favoriteArtists(own()), System.currentTimeMillis(), today, graph.youtube::artistReleases, graph.youtube::releaseDate)
            if (found != null) {
                _releases.value = found
                onDisk { files.write(RELEASES, _releases.value) }
            }
        }
        if (s.homeAuto && building?.isActive != true) building = graph.scope.launch {
            val old = _auto.value
            val history = graph.history.entries.value
            val next = withContext(Dispatchers.IO) { AutoPlaylist.buildAll(allPlays(graph.plays.load(), history), System.currentTimeMillis(), ZoneId.systemDefault(), old) }
            if (next != old) {
                _auto.value = next
                onDisk { files.write(AUTO, next) }
            }
        }
    }

    /** Neuerscheinungen stehen auf dem Bildschirm (`seenAt` wie am PC) */
    fun releasesSeen() {
        val r = _releases.value
        if (r.items.none { it.found > r.seenAt }) return
        _releases.value = r.copy(seenAt = System.currentTimeMillis())
        graph.scope.launch { onDisk { files.write(RELEASES, _releases.value) } }
    }

    fun play(mood: Mood) {
        this.mood?.cancel()
        graph.messages.show("„${mood.label}“ wird gemischt …")
        this.mood = graph.scope.launch {
            try {
                val tracks = mood.load(graph.youtube, own().map { it.track })
                graph.player.playList(tracks, from = PlayContext("mood:${mood.id}", mood.label, "Stimmung"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                graph.messages.problem("„${mood.label}“ ließ sich nicht starten", e, "Nochmal") { play(mood) }
            }
        }
    }

    private suspend fun own(): List<OwnSong> {
        val history = graph.history.entries.value
        val liked = graph.likes.ids.value
        val playlists = graph.playlists.value.list
        return withContext(Dispatchers.Default) { ownSongs(history, liked, playlists.flatMap { p -> p.items.map { it.track } }, System.currentTimeMillis()) }
    }

    private suspend fun onDisk(block: () -> Unit) = withContext(Dispatchers.IO) { block() }

    /** Nicht zweimal gleichzeitig, und nach einem Fehlschlag frühestens nach zehn Minuten wieder */
    private inner class Turn {
        private var job: Job? = null
        private var tried = -RETRY_MS

        fun start(what: String, block: suspend () -> Unit) {
            val now = SystemClock.elapsedRealtime()
            if (job?.isActive == true || now - tried < RETRY_MS) return
            tried = now
            job = graph.scope.launch {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Wavely", what, e)
                }
            }
        }
    }

    private companion object {
        const val MIXES = "daily_mixes.json"
        const val RELEASES = "new_releases.json"
        const val AUTO = "auto_playlists.json"
        const val RETRY_MS = 10 * 60 * 1000L
    }
}
