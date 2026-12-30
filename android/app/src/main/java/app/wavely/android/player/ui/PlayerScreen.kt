package app.wavely.android.player.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.PlayerPanel
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.formatTime
import app.wavely.android.features
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayerState
import app.wavely.android.player.Repeat
import app.wavely.android.player.SleepTimer
import kotlinx.coroutines.launch

/** Große Player-Ansicht. [wide]: Querformat, Cover und Bedienung nebeneinander. */
@Composable
fun PlayerScreen(graph: AppGraph, nav: Nav, wide: Boolean, onClose: () -> Unit) {
    val state by graph.player.state.collectAsStateWithLifecycle()
    val track = state.track ?: return
    val c = colors
    val panels = remember {
        listOf(PlayerPanel("Warteschlange", Icons.Queue) { QueuePanel(it, nav) }) + features.mapNotNull { it.playerPanel }
    }
    // -1 = Cover, sonst der offene Reiter
    var open by rememberSaveable { mutableIntStateOf(-1) }
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    // Nach unten ziehen schließt (nur am Kopf und am Cover, Listen sollen scrollen)
    val pull = Modifier.pointerInput(Unit) {
        detectVerticalDragGestures(
            onDragEnd = { if (offset.value > 110.dp.toPx()) onClose() else scope.launch { offset.animateTo(0f) } },
            onDragCancel = { scope.launch { offset.animateTo(0f) } },
        ) { _, by -> scope.launch { offset.snapTo((offset.value + by).coerceAtLeast(0f)) } }
    }

    Box(
        Modifier.fillMaxSize().graphicsLayer { translationY = offset.value }
            .background(Brush.verticalGradient(0f to c.accent.copy(alpha = 0.20f).compositeOver(c.bg), 0.55f to c.bg))
            // Antippen soll nicht auf die Seite darunter durchgehen
            .pointerInput(Unit) {}
            .safeDrawingPadding(),
    ) {
        if (wide) {
            Row(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    val panel = panels.getOrNull(open)
                    if (panel == null) Artwork(track, Modifier.fillMaxHeight().aspectRatio(1f).then(pull)) else panel.content(graph)
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceEvenly) {
                    Header(track, graph.player.sleep, nav, onClose, pull)
                    Titles(graph, nav, track, state)
                    Progress(graph, state)
                    Controls(graph, state)
                    PanelButtons(panels, open) { open = it }
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                Header(track, graph.player.sleep, nav, onClose, pull)
                val panel = panels.getOrNull(open)
                if (panel == null) {
                    Box(Modifier.weight(1f).fillMaxWidth().then(pull).padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Artwork(track, Modifier.aspectRatio(1f))
                    }
                } else {
                    Box(Modifier.weight(1f).fillMaxWidth()) { panel.content(graph) }
                }
                Titles(graph, nav, track, state)
                Progress(graph, state)
                Controls(graph, state)
                PanelButtons(panels, open) { open = it }
            }
        }
    }
}

@Composable
private fun Artwork(track: Track, modifier: Modifier) = Cover(track.artworkUrl, modifier, px = 1080, shape = RoundedCornerShape(16.dp))

@Composable
private fun Header(track: Track, timer: SleepTimer, nav: Nav, onClose: () -> Unit, pull: Modifier) {
    Row(Modifier.fillMaxWidth().then(pull).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClose) { Icon(Icons.Down, "Player schließen", tint = colors.text) }
        Text(track.album ?: "Läuft gerade", Modifier.weight(1f), color = colors.textDim, fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val sleep by timer.state.collectAsStateWithLifecycle()
        var choosing by remember { mutableStateOf(false) }
        IconButton({ choosing = true }) {
            val on = sleep != SleepTimer.State.Off
            Icon(Icons.Sleep, "Schlaf-Timer", Modifier.semantics { stateDescription = if (on) "an" else "aus" }, tint = if (on) colors.accent else colors.text)
        }
        if (choosing) SleepSheet(timer, sleep) { choosing = false }
        IconButton({ nav.showMenu(track) }) { Icon(Icons.More, "Menü", tint = colors.text) }
    }
}

@Composable
private fun Titles(graph: AppGraph, nav: Nav, track: Track, state: PlayerState) {
    val liked by graph.likes.ids.collectAsStateWithLifecycle()
    // Anmelden oder Abmelden blendet das Herz ein und aus
    val login by graph.ytLogin.state.collectAsStateWithLifecycle()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(track.title, Modifier.basicMarquee(), color = colors.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (state.error != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.error, Modifier.weight(1f, fill = false), color = colors.accent, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (state.errorRetry) TextButton({ graph.player.retry() }) { Text("Nochmal") }
                }
            } else {
                val artist = track.artists.firstOrNull { it.id != null }?.id
                Text(
                    track.artist.orEmpty(),
                    Modifier.clip(RoundedCornerShape(4.dp)).then(if (artist != null) Modifier.clickable(onClickLabel = "Künstler öffnen") { nav.artist(artist) } else Modifier).padding(vertical = 4.dp),
                    color = colors.textDim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (login == app.wavely.android.youtube.YtLoginState.LOGGED_IN && graph.likes.canLike(track)) {
            val on = track.id in liked
            IconButton({ graph.likes.toggle(track) }) {
                Icon(if (on) Icons.Heart else Icons.HeartOutline, if (on) "Gefällt mir nicht mehr" else "Gefällt mir", tint = if (on) colors.accent else colors.text)
            }
        }
    }
}

@Composable
private fun Progress(graph: AppGraph, state: PlayerState) {
    val position by graph.player.position.collectAsStateWithLifecycle()
    // Beim Ziehen zeigt der Regler die gewählte Stelle, gesprungen wird erst beim Loslassen
    var dragging by remember { mutableStateOf(false) }
    var chosen by remember { mutableFloatStateOf(0f) }
    val length = state.duration.toFloat().coerceAtLeast(1f)
    val shown = (if (dragging) chosen else position.toFloat()).coerceIn(0f, length)
    val c = colors
    Column {
        Slider(
            value = shown,
            onValueChange = {
                dragging = true
                chosen = it
            },
            onValueChangeFinished = {
                graph.player.seek(chosen.toDouble())
                dragging = false
            },
            valueRange = 0f..length,
            enabled = state.duration > 0,
            modifier = Modifier.height(32.dp).semantics {
                contentDescription = "Stelle im Song"
                stateDescription = "${formatTime(shown.toDouble())} von ${formatTime(state.duration)}"
            },
            thumb = { Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) { Box(Modifier.size(14.dp).background(c.accent, CircleShape)) } },
            track = {
                SliderDefaults.Track(
                    it, Modifier.height(4.dp), drawStopIndicator = null, thumbTrackGapSize = 0.dp, trackInsideCornerSize = 0.dp,
                    colors = SliderDefaults.colors(activeTrackColor = c.accent, inactiveTrackColor = c.border),
                )
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTime(shown.toDouble()), color = c.textDim, fontSize = 12.sp)
            Text(formatTime(state.duration), color = c.textDim, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Controls(graph: AppGraph, state: PlayerState) {
    val player = graph.player
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Toggle(Icons.Shuffle, "Zufall", state.queue.shuffle, if (state.queue.shuffle) "an" else "aus") { player.toggleShuffle() }
        IconButton({ player.previous() }, Modifier.size(56.dp)) { Icon(Icons.Previous, "Zurück", Modifier.size(36.dp), tint = colors.text) }
        PlayButton(state.playing, state.loading, plain = false) { player.toggle() }
        IconButton({ player.next() }, Modifier.size(56.dp)) { Icon(Icons.Next, "Weiter", Modifier.size(36.dp), tint = colors.text) }
        val repeat = state.queue.repeat
        Toggle(
            if (repeat == Repeat.ONE) Icons.RepeatOne else Icons.Repeat, "Wiederholen", repeat != Repeat.OFF,
            when (repeat) {
                Repeat.OFF -> "aus"
                Repeat.ALL -> "alle"
                Repeat.ONE -> "ein Song"
            },
        ) { player.cycleRepeat() }
    }
}

@Composable
private fun Toggle(icon: ImageVector, label: String, on: Boolean, state: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.semantics { stateDescription = state }) { Icon(icon, label, tint = if (on) colors.accent else colors.textDim) }
}

@Composable
private fun PanelButtons(panels: List<PlayerPanel>, open: Int, select: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.Center) {
        panels.forEachIndexed { i, p ->
            val on = i == open
            TextButton({ select(if (on) -1 else i) }) {
                Icon(p.icon, null, Modifier.size(20.dp), tint = if (on) colors.accent else colors.textDim)
                Spacer(Modifier.width(8.dp))
                Text(p.title, color = if (on) colors.accent else colors.textDim)
            }
        }
    }
}
