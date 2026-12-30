package app.wavely.android.feature.recap

import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** [startedAt]: seit wann es Punkte gibt */
class Discovered(val songs: Int, val points: Long, val startedAt: Long)

/** Hörstatistik (`graph.plays`) und Rückblick, nach `native/src/recap.rs` und `story.rs` */
object RecapFeature : Feature {
    lateinit var recorder: PlayRecorder
        private set

    /** Neu entdeckte Songs im Zeitraum, für die Punkte-Folie (setzt `feature/points`) */
    var discovered: suspend (Period) -> Discovered? = { null }

    /**
     * Songs als Wavely-Playlist speichern (Name, Songs). Solange das niemand setzt, fehlt der Knopf
     * „Als Playlist speichern“ am Ende der Story.
     */
    var savePlaylist: ((String, List<Track>) -> Unit)? = null

    override val screens = listOf(Screen("recap") { graph, nav, _ -> RecapScreen(graph, nav) })
    override val profileEntries = listOf(ProfileEntry("Dein Rückblick", Icons.Insights, "recap") { "Was du am meisten hörst" })

    override fun start(graph: AppGraph) {
        recorder = PlayRecorder(graph.files, graph.plays, graph.scope, Dispatchers.IO)
        recorder.recover()
        graph.scope.launch { graph.player.events.collect(recorder::handle) }
    }
}
