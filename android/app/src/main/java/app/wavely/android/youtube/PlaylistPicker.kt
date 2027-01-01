package app.wavely.android.youtube

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Problem
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Load
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.colors
import app.wavely.android.feature.playlists.DuplicateDialog
import app.wavely.android.feature.playlists.Playlist
import app.wavely.android.feature.playlists.addToPlaylist
import app.wavely.android.feature.playlists.duplicateIn
import app.wavely.android.feature.playlists.icon
import app.wavely.android.feature.playlists.playlists
import app.wavely.android.feature.playlists.songs
import app.wavely.android.player.PlaylistAdd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** „Zu Playlist hinzufügen“: Wavely-Playlists und eigene bei YouTube Music */
@Composable
fun PlaylistPicker(graph: AppGraph, tracks: List<Track>, onClose: () -> Unit) {
    var creating by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<Playlist?>(null) }
    if (creating) return NewPlaylistDialog(graph, tracks, onDone = {}, onClose = onClose)
    asking?.let { p ->
        val other = duplicateIn(graph, p, tracks[0])
        if (other != null) return DuplicateDialog(p, tracks[0], other, { addToPlaylist(graph, p, tracks) }, onClose)
    }
    val wavely by graph.playlists.state.collectAsStateWithLifecycle()
    val youtube = graph.youtube.loggedIn
    val lists by produceState<Load<List<YtCollection>>>(if (youtube) Load.Busy else Load.Ready(emptyList())) {
        if (!youtube) return@produceState
        value = try {
            Load.Ready(graph.youtube.library().playlists.filter { it.editable })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Failed(Problem.diagnose(e))
        }
    }
    ModalBottomSheet(onDismissRequest = onClose, containerColor = colors.surface) {
        Text("Zu Playlist hinzufügen", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        LazyColumn {
            item { ListRow(Icons.Plus, "Neue Playlist", tint = colors.accent, onClick = { creating = true }) }
            if (youtube && wavely.list.isNotEmpty()) item { SectionTitle("Wavely") }
            items(wavely.list) { p ->
                ListRow(p.icon, p.name, songs(p.items.size), onClick = {
                    if (tracks.size == 1 && duplicateIn(graph, p, tracks[0]) != null) {
                        asking = p
                    } else {
                        onClose()
                        addToPlaylist(graph, p, tracks)
                    }
                })
            }
            if (youtube) item { SectionTitle("YouTube Music") }
            when (val l = lists) {
                Load.Busy -> item { Loading() }
                is Load.Failed -> item { Notice(Icons.Info, "Deine YouTube-Playlists ließen sich nicht laden", l.cause.hint()) }
                is Load.Ready -> items(l.value) { p ->
                    ListRow(Icons.Queue, p.title, onClick = {
                        onClose()
                        addTo(graph, p, tracks)
                    })
                }
            }
        }
    }
}

private fun addTo(graph: AppGraph, playlist: YtCollection, tracks: List<Track>) {
    graph.scope.launch {
        try {
            // Songs anderer Dienste kommen als passender YouTube-Song in die Playlist
            graph.youtube.addToPlaylist(playlist.id, tracks.map { graph.matches.videoId(it) })
            graph.messages.show("Zu „${playlist.title}“ hinzugefügt")
            graph.player.follow("playlist/${playlist.id}", tracks.map { PlaylistAdd(it, null, last = true) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            graph.messages.problem("Das Hinzufügen hat nicht geklappt", e, "Nochmal") { addTo(graph, playlist, tracks) }
        }
    }
}

/** Neue Playlist bei Wavely oder (angemeldet) bei YouTube Music; [onDone]: bei YouTube angelegt */
@Composable
fun NewPlaylistDialog(graph: AppGraph, tracks: List<Track>, onDone: () -> Unit, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var youtube by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = colors.surface,
        title = { Text("Neue Playlist") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                if (graph.youtube.loggedIn) {
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!youtube, { youtube = false }, { Text("Wavely") })
                        FilterChip(youtube, { youtube = true }, { Text("YouTube Music") })
                    }
                }
            }
        },
        dismissButton = { TextButton(onClose) { Text("Abbrechen", color = colors.textDim) } },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val title = name.trim()
                onClose()
                if (!youtube) {
                    graph.playlists.create(title, tracks)
                    graph.messages.show("Playlist „$title“ erstellt")
                    return@TextButton
                }
                graph.scope.launch {
                    try {
                        graph.youtube.createPlaylist(title, tracks.map { graph.matches.videoId(it) })
                        graph.messages.show("Playlist „$title“ erstellt")
                        onDone()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        graph.messages.problem("Die Playlist ließ sich nicht erstellen", e)
                    }
                }
            }) { Text("Erstellen") }
        },
    )
}
