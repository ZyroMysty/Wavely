package app.wavely.android.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.colors
import app.wavely.android.features
import app.wavely.android.player.ui.MiniPlayer
import app.wavely.android.player.ui.PlayerScreen
import app.wavely.android.youtube.PlaylistPicker
import kotlinx.coroutines.flow.collectLatest

/** Rahmen der App: Seiten, Mini-Player, untere Leiste (quer: seitlich) und darüber die große Player-Ansicht */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppShell(graph: AppGraph, openPlayerRequest: Int) {
    val controller = rememberNavController()
    var playerOpen by rememberSaveable { mutableStateOf(false) }
    val nav = remember(controller) { Nav(controller, { playerOpen = true }, { playerOpen = false }) }
    LaunchedEffect(openPlayerRequest) { if (openPlayerRequest > 0) playerOpen = true }

    val start = remember { Tab.entries.firstOrNull { it.route == graph.settings.value.startView } ?: Tab.HOME }
    var tab by rememberSaveable { mutableStateOf(start) }
    val destination = controller.currentBackStackEntryAsState().value?.destination?.route
    LaunchedEffect(destination) { Tab.entries.firstOrNull { it.route == destination }?.let { tab = it } }

    fun select(next: Tab) {
        if (next == tab && destination != next.route) {
            // Nochmal antippen: zurück zum Anfang des Reiters
            if (controller.popBackStack(next.route, inclusive = false)) return
        }
        tab = next
        controller.navigate(next.route) {
            popUpTo(controller.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    val player by graph.player.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        graph.messages.messages.collectLatest { m ->
            val result = snackbar.showSnackbar(m.text, m.action, duration = if (m.action == null) SnackbarDuration.Short else SnackbarDuration.Long)
            if (result == SnackbarResult.ActionPerformed) m.onAction()
        }
    }

    val pages: @Composable (Modifier) -> Unit = { modifier ->
        NavHost(controller, start.route, modifier, enterTransition = { fadeIn(tween(180)) }, exitTransition = { fadeOut(tween(120)) }) {
            features.flatMap { it.screens }.forEach { screen ->
                composable(screen.route) { entry -> screen.content(graph, nav) { entry.arguments?.getString(it).orEmpty() } }
            }
        }
    }
    val mini: @Composable () -> Unit = {
        AnimatedVisibility(player.track != null, enter = fadeIn(), exit = ExitTransition.None) {
            MiniPlayer(graph) { playerOpen = true }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(colors.bg)) {
        val wide = maxHeight < 480.dp
        // Beim Tippen gehört der Platz der Seite: Mini-Player und Leiste ausblenden
        val typing = WindowInsets.isImeVisible
        val bars = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        val bottomBar = !wide && !typing
        // Ein Gerüst für hoch und quer: Stünden die Seiten an zwei Stellen, verlören sie beim Drehen ihre Eingaben
        // Unter der offenen Player-Ansicht soll auch eine Vorlesehilfe nichts mehr finden
        val covered = playerOpen && player.track != null
        Row(Modifier.fillMaxSize().then(if (covered) Modifier.clearAndSetSemantics { } else Modifier).windowInsetsPadding(bars.only(WindowInsetsSides.Horizontal))) {
            if (wide) {
                NavigationRail(containerColor = colors.surface) {
                    Tab.entries.forEach { t ->
                        NavigationRailItem(
                            tab == t, { select(t) }, { Icon(t.icon, t.label) }, label = null,
                            colors = NavigationRailItemDefaults.colors(selectedIconColor = colors.accent, unselectedIconColor = colors.textDim, indicatorColor = colors.accentSoft),
                        )
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Column(Modifier.weight(1f).then(if (bottomBar) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else if (typing) Modifier else Modifier.navigationBarsPadding())) {
                    pages(Modifier.weight(1f))
                    if (!typing) {
                        features.forEach { it.banner?.invoke(graph, nav) }
                        mini()
                    }
                }
                if (bottomBar) {
                    NavigationBar(containerColor = colors.surface, tonalElevation = 0.dp) {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(
                                tab == t, { select(t) }, { Icon(t.icon, null) }, label = { Text(t.label, maxLines = 1) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = colors.accent, selectedTextColor = colors.text, indicatorColor = colors.accentSoft,
                                    unselectedIconColor = colors.textDim, unselectedTextColor = colors.textDim,
                                ),
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            covered,
            enter = slideInVertically(tween(280)) { it }, exit = slideOutVertically(tween(240)) { it },
        ) {
            BackHandler { playerOpen = false }
            PlayerScreen(graph, nav, wide) { playerOpen = false }
        }

        // Über der unteren Leiste bzw. dem Mini-Player, damit nichts verdeckt wird
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (playerOpen) 12.dp else if (wide) 72.dp else 148.dp))
    }

    nav.menu?.let { TrackMenuSheet(graph, nav, it) }
    nav.picking?.let { PlaylistPicker(graph, it, nav::closePicker) }
}
