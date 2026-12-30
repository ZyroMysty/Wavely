package app.wavely.android.feature.points

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.feature.recap.RecapFeature
import app.wavely.android.feature.recap.formatNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Punkte für neu entdeckte Songs und Wochen-Challenges, nach `native/src/points.rs` und `challenges.rs` */
object PointsFeature : Feature {
    /** Auch für andere Funktionen: [Points.songSent], [Points.playlistSent], [Points.togetherWithOthers], [Points.state] */
    lateinit var points: Points
        private set

    override val screens = listOf(Screen("points") { graph, nav, _ -> PointsScreen(graph, nav) })
    override val profileEntries = listOf(
        ProfileEntry("Deine Punkte", Star, "points") { graph ->
            val on = graph.settings.state.collectAsStateWithLifecycle().value.moduleOn("points")
            val week = points.state.collectAsStateWithLifecycle().value?.summary?.week ?: 0
            if (on) "${formatNumber(week)} diese Woche" else "Ausgeschaltet"
        },
    )
    override val homeSection = homePoints

    override fun start(graph: AppGraph) {
        points = Points(graph.files, graph.plays, graph.settings, graph.messages, { graph.account.session.value }, graph.scope, Dispatchers.IO)
        RecapFeature.discovered = points::discovered
        graph.scope.launch { graph.player.events.collect(points::handle) }
        // Mit Konto oder Freunden ändert sich, welche Challenges möglich sind
        graph.scope.launch {
            combine(graph.settings.state, graph.account.session) { s, session -> s.modules to session?.uid }.distinctUntilChanged().collect { points.refresh() }
        }
    }
}
