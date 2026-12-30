package app.wavely.android.feature.lyrics

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Problem
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.Load
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.colors
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay

/** So oft wird nachgesehen, welche Zeile dran ist */
private const val TICK_MS = 100L

/** Nach dem Blättern von Hand so lange nicht mitlaufen */
private const val PAUSE_MS = 4000L

@Composable
fun LyricsPanel(graph: AppGraph) {
    val state by graph.player.state.collectAsStateWithLifecycle()
    val track = state.track ?: return
    var attempt by remember(track.key) { mutableIntStateOf(0) }
    var lyrics by remember(track.key) {
        mutableStateOf<Load<Lyrics?>>(LyricsFeature.cached(track)?.let { Load.Ready(it.getOrNull()) } ?: Load.Busy)
    }
    LaunchedEffect(track.key, attempt) {
        if (lyrics is Load.Ready) return@LaunchedEffect
        lyrics = Load.Busy
        lyrics = try {
            Load.Ready(LyricsFeature.load(track))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Wavely", "Songtext", e)
            Load.Failed(Problem.diagnose(e))
        }
    }
    when (val now = lyrics) {
        Load.Busy -> Loading()
        is Load.Failed -> Notice(Icons.Lyrics, "Der Songtext ließ sich nicht laden", now.cause.hint(), action = "Nochmal versuchen") { attempt++ }
        is Load.Ready -> when {
            now.value == null -> Notice(Icons.Lyrics, "Kein Songtext gefunden", "Zu diesem Song kennt Wavely keinen Text.")
            now.value.lines.isNotEmpty() -> Synced(graph, track, now.value)
            else -> Plain(now.value)
        }
    }
}

/** Mitlaufender Text: Die aktuelle Zeile bleibt in der Mitte, antippen springt dorthin */
@Composable
private fun Synced(graph: AppGraph, track: Track, lyrics: Lyrics) {
    var current by remember(track.key) { mutableIntStateOf(lyrics.lineAt(graph.player.exactPosition())) }
    val rows = rememberLazyListState(initialFirstVisibleItemIndex = (current - 3).coerceAtLeast(0))
    val dragged by rows.interactionSource.collectIsDraggedAsState()
    var follow by remember { mutableStateOf(true) }

    LaunchedEffect(track.key, lyrics) {
        while (true) {
            current = lyrics.lineAt(graph.player.exactPosition())
            delay(TICK_MS)
        }
    }
    LaunchedEffect(dragged) {
        if (dragged) {
            follow = false
        } else if (!follow) {
            delay(PAUSE_MS)
            follow = true
        }
    }
    LaunchedEffect(current, follow) {
        if (!follow) return@LaunchedEffect
        val info = rows.layoutInfo
        val size = info.visibleItemsInfo.firstOrNull { it.index == current }?.size ?: 0
        val middle = (info.viewportEndOffset - info.viewportStartOffset - size) / 2
        rows.animateScrollToItem(current.coerceAtLeast(0), -middle.coerceAtLeast(0))
    }

    LazyColumn(Modifier.fillMaxSize().padding(bottom = 12.dp), rows, contentPadding = PaddingValues(vertical = 24.dp)) {
        itemsIndexed(lyrics.lines) { i, line ->
            val on = i == current
            val color by animateColorAsState(if (on) colors.text else colors.textDim.copy(alpha = if (i < current) 0.55f else 0.85f))
            Text(
                line.text.ifEmpty { "♪" },
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "Hierher springen") {
                        graph.player.seek(line.at)
                        current = i
                        follow = true
                    }
                    .semantics { selected = on }.padding(horizontal = 8.dp, vertical = 9.dp),
                color = color, fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
            )
        }
        item { Source(lyrics.source) }
    }
}

@Composable
private fun Plain(lyrics: Lyrics) {
    LazyColumn(Modifier.fillMaxSize().padding(bottom = 12.dp), contentPadding = PaddingValues(vertical = 16.dp)) {
        item { Text(lyrics.plain.orEmpty(), Modifier.padding(horizontal = 8.dp), color = colors.text, fontSize = 17.sp, lineHeight = 27.sp) }
        item { Source(lyrics.source) }
    }
}

@Composable
private fun Source(name: String) = Text("Quelle: $name", Modifier.padding(horizontal = 8.dp, vertical = 20.dp), color = colors.textDim, fontSize = 12.sp)
