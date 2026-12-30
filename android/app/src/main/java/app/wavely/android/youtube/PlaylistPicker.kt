package app.wavely.android.youtube

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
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
import app.wavely.android.AppGraph
import app.wavely.android.core.Problem
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Load
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.colors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** „Zu YouTube-Playlist hinzufügen“: eigene Playlists zur Auswahl */
@Composable
fun PlaylistPicker(graph: AppGraph, tracks: List<Track>, onClose: () -> Unit) {
    var creating by remember { mutableStateOf(false) }
    if (creating) return NewPlaylistDialog(graph, tracks, onDone = {}, onClose = onClose)
    val lists by produceState<Load<List<YtCollection>>>(Load.Busy) {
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
        ListRow(Icons.Plus, "Neue Playlist", tint = colors.accent, onClick = { creating = true })
        when (val l = lists) {
            Load.Busy -> Loading()
            is Load.Failed -> Notice(Icons.Info, "Deine Playlists ließen sich nicht laden", l.cause.hint())
            is Load.Ready -> LazyColumn {
                items(l.value) { p ->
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            graph.messages.problem("Das Hinzufügen hat nicht geklappt", e, "Nochmal") { addTo(graph, playlist, tracks) }
        }
    }
}

@Composable
fun NewPlaylistDialog(graph: AppGraph, tracks: List<Track>, onDone: () -> Unit, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = colors.surface,
        title = { Text("Neue Playlist") },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
        dismissButton = { TextButton(onClose) { Text("Abbrechen", color = colors.textDim) } },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val title = name.trim()
                onClose()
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
