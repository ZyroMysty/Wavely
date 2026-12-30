package app.wavely.android.player.ui

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.launch

private class Entry(val key: String, val track: Track)

/** Derselbe Song kann mehrmals vorkommen: Schlüssel mit laufender Nummer */
private fun entries(tracks: List<Track>): List<Entry> {
    val seen = HashMap<String, Int>()
    return tracks.map { t -> Entry(t.key + "#" + seen.merge(t.key, 1, Int::plus), t) }
}

/** Warteschlange: antippen springt, am Griff ziehen sortiert um */
@Composable
fun QueuePanel(graph: AppGraph, nav: Nav) {
    val state by graph.player.state.collectAsStateWithLifecycle()
    val queue = state.queue
    // Beim Ziehen gilt die eigene Reihenfolge, übernommen wird erst beim Loslassen
    var list by remember(queue.tracks) { mutableStateOf(entries(queue.tracks)) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var from by remember { mutableIntStateOf(-1) }
    var shift by remember { mutableFloatStateOf(0f) }
    val current = queue.index
    val rows = rememberLazyListState(initialFirstVisibleItemIndex = (current - 1).coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    LaunchedEffect(current) { if (dragged == null && rows.layoutInfo.visibleItemsInfo.none { it.index == current }) rows.animateScrollToItem((current - 1).coerceAtLeast(0)) }

    fun drag(by: Float) {
        val key = dragged ?: return
        shift += by
        val info = rows.layoutInfo
        val self = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val middle = self.offset + shift + self.size / 2
        val over = info.visibleItemsInfo.firstOrNull { it.key != key && middle.toInt() in it.offset..(it.offset + it.size) }
        if (over != null) {
            val a = list.indexOfFirst { it.key == key }
            val b = list.indexOfFirst { it.key == over.key }
            if (a >= 0 && b >= 0) {
                shift += self.offset - (if (b > a) over.offset + over.size - self.size else over.offset)
                list = list.toMutableList().apply { add(b, removeAt(a)) }
            }
        }
        // Am Rand weiterscrollen
        val edge = 48
        val scroll = when {
            self.offset + shift < info.viewportStartOffset + edge -> -24f
            self.offset + shift + self.size > info.viewportEndOffset - edge -> 24f
            else -> 0f
        }
        if (scroll != 0f) scope.launch { shift += rows.scrollBy(scroll) }
    }

    fun drop() {
        val to = list.indexOfFirst { it.key == dragged }
        dragged = null
        shift = 0f
        if (from >= 0 && to >= 0 && from != to) graph.player.move(from, to)
        from = -1
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Warteschlange", Modifier.weight(1f), color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            if (queue.tracks.size > 1) TextButton({ graph.player.clearQueue() }) { Text("Leeren", color = colors.accent) }
        }
        LazyColumn(Modifier.fillMaxSize(), rows) {
            itemsIndexed(list, key = { _, e -> e.key }) { i, e ->
                val index by rememberUpdatedState(i)
                val mine = dragged == e.key
                Column(
                    Modifier.zIndex(if (mine) 1f else 0f)
                        .graphicsLayer {
                            translationY = if (mine) shift else 0f
                            alpha = if (mine) 0.9f else 1f
                        }
                        .then(if (mine) Modifier else Modifier.animateItem()),
                ) {
                    if (dragged == null && i == queue.autoFrom) {
                        Text("Autoplay – passend zu deiner Musik", Modifier.padding(top = 14.dp, bottom = 6.dp), color = colors.textDim, fontSize = 13.sp)
                    }
                    val playing = dragged == null && i == current
                    TrackRow(
                        e.track,
                        onClick = { if (i != current) graph.player.jump(i) },
                        onMenu = {
                            nav.showMenu(e.track, if (i == current) emptyList() else listOf(TrackAction("Aus der Warteschlange entfernen", Icons.Trash) { graph.player.remove(i) }))
                        },
                        modifier = Modifier.semantics {
                            customActions = listOf(
                                CustomAccessibilityAction("Nach oben") { graph.player.move(i, i - 1); true },
                                CustomAccessibilityAction("Nach unten") { graph.player.move(i, i + 1); true },
                            )
                        },
                        playing = playing,
                        inset = 0.dp,
                    ) {
                        Box(
                            Modifier.size(44.dp).pointerInput(e.key) {
                                detectDragGestures(
                                    onDragStart = {
                                        dragged = e.key
                                        from = index
                                        shift = 0f
                                    },
                                    onDragEnd = ::drop,
                                    onDragCancel = ::drop,
                                ) { change, amount ->
                                    change.consume()
                                    drag(amount.y)
                                }
                            },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Drag, null, tint = colors.textDim) }
                    }
                }
            }
        }
    }
}
