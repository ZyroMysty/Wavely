package app.wavely.android.feature.recap

import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Hörstatistik (`graph.plays`) und Rückblick, nach `native/src/recap.rs` und `story.rs` */
object RecapFeature : Feature {
    lateinit var recorder: PlayRecorder
        private set

    override fun start(graph: AppGraph) {
        recorder = PlayRecorder(graph.files, graph.plays, graph.scope, Dispatchers.IO)
        recorder.recover()
        graph.scope.launch { graph.player.events.collect(recorder::handle) }
    }
}
