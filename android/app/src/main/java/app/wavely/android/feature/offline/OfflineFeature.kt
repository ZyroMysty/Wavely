package app.wavely.android.feature.offline

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.feature.playlists.playlists
import app.wavely.android.feature.playlists.songs
import app.wavely.android.youtube.YtStreams
import coil3.ImageLoader
import coil3.SingletonImageLoader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Songs, Playlists und Alben herunterladen und ohne Internet hören */
object OfflineFeature : Feature {
    lateinit var offline: Offline
        private set
    lateinit var downloader: Downloader
        private set

    override val screens = listOf(
        Screen("offline") { graph, nav, _ -> OfflineScreen(graph, nav) },
        Screen("offline/{id}") { graph, nav, args -> OfflineCollectionScreen(graph, nav, args("id")) },
    )
    override val profileEntries = listOf(ProfileEntry("Offline-Songs", Icons.Download, "offline") { offlineSummary(it) })

    /** Ohne Internet führt die Startseite zu dem, was trotzdem geht */
    override val homeSection: @Composable (AppGraph, app.wavely.android.navigation.Nav) -> Unit = { graph, nav ->
        val online by graph.device.online.collectAsStateWithLifecycle()
        if (!online) ListRow(Icons.Downloaded, "Kein Internet", "Deine Offline-Songs laufen trotzdem – hier antippen", onClick = { nav.go("offline") })
    }

    override fun start(graph: AppGraph) {
        offline = Offline(graph.files, graph.scope, Dispatchers.IO, graph.messages, { graph.device.online.value }) { load(graph) }
        // Eigene Adressen, weil die Download-Qualität eine andere sein kann als beim Streamen
        val streams = YtStreams(graph.http) { graph.settings.value.downloadQuality }
        downloader = Downloader(offline, graph.http, graph.matches::videoId, streams::get) { t, cause ->
            graph.messages.show("„${t.title}“ ließ sich nicht offline speichern. ${cause.hint()}")
        }
        SingletonImageLoader.setSafe { context -> ImageLoader.Builder(context).components { add(OfflineCovers(offline::cover)) }.build() }

        if (offline.value.pending.isNotEmpty()) load(graph)
        graph.scope.launch {
            graph.settings.state.map { it.downloadWifiOnly }.distinctUntilChanged().drop(1).collect { if (offline.value.pending.isNotEmpty()) load(graph, restart = true) }
        }
        graph.scope.launch { graph.settings.state.map { it.downloadQuality }.distinctUntilChanged().drop(1).collect { streams.clear() } }
        // Gespeicherte Wavely-Playlists bleiben aktuell
        graph.scope.launch {
            graph.playlists.state.collect { all ->
                offline.value.collections.filter { it.kind == OfflineCollection.WAVELY }.forEach { c ->
                    // rev -1: gemeinsame Playlist, deren Songs noch nicht geladen sind
                    all[c.id]?.takeIf { it.shared?.rev != -1L }?.let { p -> offline.refresh(p.id, p.name, p.artwork, p.items.map { it.track }) }
                }
            }
        }
        graph.scope.launch { suggestOffline(graph) }
    }

    /** Song geht ohne Internet nicht: anbieten, was gespeichert ist */
    private suspend fun suggestOffline(graph: AppGraph) = graph.player.state.map { it.error != null }.distinctUntilChanged().collect { failed ->
        val saved = offline.value.tracks.values.filter { it.done }.map { it.track }
        if (!failed || graph.device.online.value || saved.isEmpty()) return@collect
        graph.messages.show("Kein Internet. Deine Offline-Songs laufen trotzdem.", "Abspielen") {
            val queue = graph.player.state.value.queue.tracks.filter { it.id in offline.value.done }
            graph.player.playList(queue.ifEmpty { saved })
        }
    }

    /** Laden anstoßen; ein laufender Durchlauf nimmt neu Vorgemerktes von selbst mit */
    fun load(graph: AppGraph, restart: Boolean = false) {
        if (!restart && downloader.takesMore()) return
        askForNotification(graph)
        OfflineWorker.enqueue(graph.app, graph.settings.value.downloadWifiOnly)
    }

    private var asked = false

    private fun askForNotification(graph: AppGraph) {
        if (asked || Build.VERSION.SDK_INT < 33) return
        val activity = graph.device.activity ?: return
        asked = true
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) ActivityCompat.requestPermissions(activity, arrayOf(permission), 0)
    }

    override suspend fun localFile(graph: AppGraph, track: Track): File? = offline.file(track)

    override fun trackActions(graph: AppGraph, track: Track): List<TrackAction> {
        val saved = offline.value.tracks[track.id]
        return listOf(
            when {
                saved == null -> TrackAction("Offline speichern", Icons.Download) { save(graph, listOf(track)) }
                saved.done -> TrackAction("Offline entfernen", Icons.Downloaded) {
                    offline.change { it.removeTrack(track.id) }
                    graph.messages.show("Offline-Song entfernt")
                }
                else -> TrackAction("Nicht mehr offline speichern", Icons.Close) { offline.change { it.removeTrack(track.id) } }
            },
        )
    }

    fun save(graph: AppGraph, tracks: List<Track>, collection: OfflineCollection? = null) =
        offline.save(tracks, collection, waiting = graph.settings.value.downloadWifiOnly && !graph.device.unmetered.value)
}

val AppGraph.offline: Offline get() = OfflineFeature.offline

@Composable
fun offlineSummary(graph: AppGraph): String {
    val index by graph.offline.state.collectAsStateWithLifecycle()
    val waiting = index.pending.size
    return when {
        waiting > 0 -> "${songs(index.done.size)} · $waiting noch zu laden"
        index.done.isEmpty() -> "Auch ohne Internet hören"
        else -> songs(index.done.size)
    }
}
