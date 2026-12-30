package app.wavely.android.feature.sync

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.ui.Icons
import app.wavely.android.feature.points.PointsFeature
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayerEvent
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Abgleich zwischen Geräten ([CloudSync]) und „Am PC gehört … Weiterhören“ ([ResumeSync]). Läuft nur,
 * solange die App offen ist oder Musik spielt.
 */
object SyncFeature : Feature {
    internal lateinit var sync: CloudSync
        private set
    private lateinit var graph: AppGraph
    private lateinit var resume: ResumeSync

    private val _offer = MutableStateFlow<Offer?>(null)
    internal val offer: StateFlow<Offer?> = _offer.asStateFlow()

    /** Sofort abgleichen; `true` = auch Einstellungen und Challenges ansehen */
    private val requests = Channel<Boolean>(Channel.CONFLATED)
    private var open = 0
    private var checkedAt = 0L

    override val screens = listOf(Screen("sync") { graph, nav, _ -> SyncScreen(graph, nav) })
    override val profileEntries = listOf(ProfileEntry("Abgleich", Icons.Refresh, "sync") { graph -> syncLine(graph) })
    override val banner: @Composable (AppGraph, Nav) -> Unit = { _, _ ->
        offer.collectAsStateWithLifecycle().value?.let { ResumeBanner(it, ::take, ::dismiss) }
    }

    internal fun syncNow() {
        requests.trySend(true)
    }

    override fun start(graph: AppGraph) {
        this.graph = graph
        val points = PointsFeature.points
        sync = CloudSync(graph.files, graph.account, graph.settings, graph.plays, graph.history, points, Dispatchers.IO)
        resume = ResumeSync(graph.account, Build.MODEL ?: "Handy")
        val scope = graph.scope

        scope.launch {
            graph.account.session.map { it?.uid }.distinctUntilChanged().collect { uid ->
                points.hold = uid != null && !sync.knowsPlays(uid)
                if (uid == null) _offer.value = null else {
                    syncNow()
                    checkedAt = 0
                    checkResume()
                }
            }
        }
        scope.launch {
            while (true) {
                val active = open > 0 || graph.player.state.value.playing
                val force = if (active) withTimeoutOrNull(EVERY) { requests.receive() } else requests.receive()
                sync.run(force ?: false)
            }
        }
        scope.launch {
            graph.settings.changes.collectLatest { change ->
                withContext(Dispatchers.IO) { sync.noteSettings(change.at) }
                // Mehrere Änderungen kurz hintereinander zusammen hochladen
                delay(3000)
                syncNow()
            }
        }
        scope.launch {
            graph.player.state.map { it.playing }.distinctUntilChanged().collect { playing ->
                if (playing) {
                    _offer.value = null
                    requests.trySend(false)
                } else if (resume.paused(graph.player.state.value.track)) {
                    upload(playing = false)
                }
            }
        }
        scope.launch {
            graph.player.events.filterIsInstance<PlayerEvent.Progress>().collect { if (resume.due(it.track, it.position)) upload(playing = true) }
        }
        graph.app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (open++ > 0) return
                syncNow()
                checkResume()
            }

            // Beim Verlassen noch einmal, damit das andere Gerät gleich alles hat
            override fun onActivityStopped(activity: Activity) {
                if (--open == 0) syncNow()
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun upload(playing: Boolean) {
        val (queue, position) = graph.player.state.value.queue to graph.player.position.value
        graph.scope.launch {
            try {
                resume.upload(queue, position, playing)
            } catch (_: IOException) {
                // Die nächste Minute schreibt wieder
            }
        }
    }

    /** Nicht stören, wenn hier schon etwas läuft oder gemeinsam gehört wird */
    private fun mayAsk() = graph.player.state.value.let { !it.playing && !it.loading } && graph.player.interceptor == null &&
        !graph.player.followsOther && !PointsFeature.points.togetherWithOthers()

    private fun checkResume() {
        val session = graph.account.session.value ?: return
        val now = System.currentTimeMillis()
        if (open == 0 || !mayAsk() || now - checkedAt in 0 until ASK_EVERY) return
        checkedAt = now
        graph.scope.launch {
            val found = try {
                resume.offer()
            } catch (_: IOException) {
                checkedAt = 0
                null
            }
            // Beim allerersten Mal muss der Abgleich das Konto erst kennen
            if (found == null) return@launch
            withTimeoutOrNull(EVERY) { while (!sync.ready(session.uid)) delay(200) }
            if (mayAsk() && sync.ask(session.uid, found.syncedAt)) _offer.value = found
        }
    }

    private fun take(offer: Offer) {
        _offer.value = null
        if (mayAsk()) graph.player.playQueue(offer.resume.toQueue(), offer.resume.position)
    }

    private fun dismiss() {
        _offer.value = null
    }

    private const val EVERY = 60_000L

    /** Beim schnellen Hin- und Herwechseln nicht jedes Mal nachsehen */
    private const val ASK_EVERY = 10_000L
}
