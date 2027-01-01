package app.wavely.android.feature.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.Load
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.LoadModel
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SecondaryButton
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.formatTime
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.feature.offline.OfflineCollection
import app.wavely.android.feature.offline.OfflineRow
import app.wavely.android.feature.playlists.Reorder
import app.wavely.android.feature.playlists.SortButton
import app.wavely.android.feature.playlists.SortMode
import app.wavely.android.feature.playlists.sortedFor
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.LIKED_ID
import app.wavely.android.youtube.YtCollection
import app.wavely.android.youtube.YtCollectionDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Zeile mit eigenem Schlüssel, auch wenn ein Song mehrmals vorkommt */
private class Row(val key: String, val track: Track)

private fun rowsOf(tracks: List<Track>): List<Row> {
    val seen = HashMap<String, Int>()
    return tracks.map { t -> Row("${t.id}#${seen.merge(t.id, 1, Int::plus)}", t) }
}

/** Album oder Playlist */
@Composable
fun CollectionScreen(graph: AppGraph, nav: Nav, kind: String, id: String) {
    val model = rememberLoad("$kind:$id") { graph.youtube.collection(kind, id) }
    val player by graph.player.state.collectAsStateWithLifecycle()
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val album = kind == "album"
    Column(Modifier.fillMaxSize()) {
        TopBar(if (album) "Album" else "Playlist", nav::back)
        LoadContent(model) { detail ->
            val own = detail.info.editable && id != LIKED_ID
            val sort = if (album) SortMode() else SortMode.parse(settings.listSort["youtube:$id"])
            val rows = remember(detail.tracks, sort) { rowsOf(detail.tracks).sortedFor(sort, Row::track) { 0 } }
            val byKey = remember(rows) { rows.associateBy { it.key } }
            val tracks = remember(rows) { rows.map { it.track } }
            val list = rememberLazyListState()
            // Scheitert das Ändern sofort, sieht die Oberfläche die neue Liste nie: Reihenfolge dann neu aufbauen
            var refused by remember { mutableIntStateOf(0) }
            val reorder = remember(rows, refused) { Reorder(list, rows.map { it.key }) { key, after -> move(graph, model, id, key, after) { refused++ } } }
            reorder.EdgeScroll()
            val movable = own && sort.field == null && rows.size > 1
            val from = PlayContext("$kind/$id", detail.info.title, if (album) "Album" else "Playlist", detail.info.artworkUrl)
            LazyColumn(state = list, contentPadding = listPadding) {
                item { CollectionHeader(detail.info, tracks, { graph.player.playList(tracks, from = from) }, { graph.player.playShuffled(tracks, from) }) }
                if (tracks.isNotEmpty()) item { OfflineRow(graph, OfflineCollection(id, kind, detail.info.title, detail.info.subtitle, detail.info.artworkUrl), tracks) }
                if (tracks.isEmpty()) item { Notice(Icons.Music, "Noch keine Songs", null) }
                if (!album && tracks.size > 1) item { SortButton(graph, "youtube:$id", sort, own) }
                itemsIndexed(reorder.order, key = { _, key -> key }) { i, key ->
                    val row = byKey[key] ?: return@itemsIndexed
                    TrackRow(
                        row.track,
                        onClick = { graph.player.playList(tracks, rows.indexOf(row), from) },
                        onMenu = {
                            nav.showMenu(row.track, if (own) listOf(TrackAction("Aus dieser Playlist entfernen", Icons.Trash) { remove(graph, model, id, row.track) }) else emptyList())
                        },
                        modifier = reorder.modifier(this, key, movable),
                        playing = player.track?.sameAs(row.track) == true,
                        number = if (album) i + 1 else null,
                    ) { if (movable) reorder.Handle(key) }
                }
            }
        }
    }
}

/** Zeile [key] hinter [after] (`null`: ganz nach oben): sofort zeigen; klappt es bei YouTube nicht, zurück */
private fun move(graph: AppGraph, model: LoadModel<YtCollectionDetail>, playlist: String, key: String, after: String?, onRefused: () -> Unit) {
    val old = (model.state.value as? Load.Ready)?.value?.tracks ?: return
    val keys = rowsOf(old).map { it.key }
    val from = keys.indexOf(key)
    val to = (keys - key).indexOf(after) + 1
    if (from < 0 || from == to) return
    val new = old.toMutableList().apply { add(to, removeAt(from)) }
    model.update { it.copy(tracks = new) }
    graph.scope.launch {
        try {
            graph.youtube.moveInPlaylist(playlist, old.map { it.id }, from, to)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            model.update { if (it.tracks == new) it.copy(tracks = old) else it }
            onRefused()
            graph.messages.problem("Die Reihenfolge ließ sich nicht ändern", e)
        }
    }
}

/** Sofort aus der Liste nehmen; klappt es bei YouTube nicht, neu laden */
private fun remove(graph: AppGraph, model: LoadModel<YtCollectionDetail>, playlist: String, track: Track) {
    model.update { d ->
        val at = d.tracks.indexOfFirst { it.sameAs(track) }
        if (at < 0) d else d.copy(tracks = d.tracks.filterIndexed { i, _ -> i != at })
    }
    graph.scope.launch {
        try {
            graph.youtube.removeFromPlaylist(playlist, track.id)
            graph.messages.show("Aus der Playlist entfernt")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            model.reload(quiet = true)
            graph.messages.problem("Der Song ließ sich nicht entfernen", e)
        }
    }
}

@Composable
fun CollectionHeader(info: YtCollection, tracks: List<Track>, onPlay: () -> Unit, onShuffle: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Cover(info.artworkUrl, Modifier.size(128.dp), px = 400, icon = Icons.Album)
            Spacer(Modifier.width(16.dp))
            Column {
                Text(info.title, color = colors.text, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis, lineHeight = 26.sp)
                info.subtitle?.let { Text(it, color = colors.textDim, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                val length = tracks.sumOf { it.duration }
                val songs = if (tracks.size == 1) "1 Song" else "${tracks.size} Songs"
                Text(if (length > 0) "$songs · ${formatTime(length)}" else songs, color = colors.textDim, fontSize = 13.sp)
            }
        }
        if (tracks.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryButton("Abspielen", onPlay, Modifier.weight(1f), Icons.Play)
                SecondaryButton("Zufall", onShuffle, Modifier.weight(1f), Icons.Shuffle)
            }
        }
    }
}
