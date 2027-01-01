package app.wavely.android.feature.playlists

import android.util.Log
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.colors
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlaylistAdd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Wavely-Playlists: Songs aus allen Quellen, auch ohne Konto; mit Konto auf allen Geräten gleich */
object PlaylistsFeature : Feature {
    lateinit var store: PlaylistStore
        private set

    override val screens = listOf(Screen("wavely/{id}") { graph, nav, args -> PlaylistScreen(graph, nav, args("id")) })

    override fun start(graph: AppGraph) {
        store = PlaylistStore(graph.files, graph.scope, Dispatchers.IO)
        graph.scope.launch {
            graph.account.session.map { s -> s?.let { Member(it.uid, it.name) } }.distinctUntilChanged().collect { me -> store.apply { it.signedIn(me) } }
        }
        // Neue Songs der Playlist, die gerade läuft (von hier, von Freunden oder anderen Geräten)
        graph.scope.launch {
            var before = store.value
            store.state.collect { after ->
                val key = graph.player.state.value.from?.key.orEmpty()
                val id = key.removePrefix("wavely/")
                val (old, new) = before[id] to after[id]
                before = after
                if (id != key && old != null && new != null) graph.player.follow(key, addedItems(old.items, new.items))
            }
        }
        val sync = PlaylistSync(store, graph.account.firestore)
        whileOnline(graph, 5 * 60_000, "Playlists abgleichen", store.edits) { uid -> sync.sync(uid) }
    }
}

/** Was in [new] gegenüber [old] dazugekommen ist, in Reihenfolge der Playlist */
fun addedItems(old: List<Item>, new: List<Item>): List<PlaylistAdd> {
    val known = old.mapTo(HashSet()) { it.id }
    val end = new.indexOfLast { it.id in known } + 1
    return new.withIndex().filter { it.value.id !in known }.map { (i, item) -> PlaylistAdd(item.track, new.getOrNull(i - 1)?.track, i >= end) }
}

/**
 * [run] ausführen, wenn man angemeldet ist: sobald die App zu sehen ist und Internet hat, danach alle
 * [every] Millisekunden und kurz nach jeder Änderung ([edits]). Hat es nicht geklappt, kommt der nächste
 * Versuch früher.
 */
fun whileOnline(graph: AppGraph, every: Long, what: String, edits: Flow<Unit>, run: suspend (uid: String) -> Unit) {
    suspend fun works(uid: String) = try {
        withContext(Dispatchers.Default) { run(uid) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Wavely", what, e)
        false
    }
    val edited = Channel<Unit>(Channel.CONFLATED)
    graph.scope.launch {
        // Mehrere Änderungen hintereinander zusammen hochladen
        edits.collectLatest {
            delay(1500)
            edited.send(Unit)
        }
    }
    graph.scope.launch {
        combine(graph.account.session, graph.device.online, graph.device.foreground) { s, online, visible -> s?.uid.takeIf { online && visible } }
            .distinctUntilChanged().collectLatest { uid ->
                while (uid != null) {
                    val wait = if (works(uid)) every else minOf(every, 30_000)
                    withTimeoutOrNull(wait) { edited.receive() }
                }
            }
    }
}

val AppGraph.playlists: PlaylistStore get() = PlaylistsFeature.store

fun songs(n: Int) = if (n == 1) "1 Song" else "$n Songs"

fun Nav.playlist(id: String) = go("wavely/$id")

val Playlist.icon get() = if (shared != null) Icons.Group else Icons.Queue

/** Abschnitt in der Bibliothek */
fun LazyGridScope.wavelyPlaylists(nav: Nav, playlists: Playlists, onNew: () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Wavely-Playlists", action = "Neu", onAction = onNew) }
    items(playlists.list, key = { "wavely:${it.id}" }) { p ->
        val kind = if (p.shared != null) "Gemeinsam · " else ""
        Tile(p.name, kind + songs(p.items.size), p.artwork, { nav.playlist(p.id) }, icon = p.icon)
    }
}

/**
 * Song, der derselbe wie [track] ist, aber aus einer anderen Quelle schon in der Playlist steht. Dann
 * wird erst nachgefragt; genau derselbe Eintrag wird beim Hinzufügen einfach übersprungen.
 */
fun duplicateIn(graph: AppGraph, playlist: Playlist, track: Track): Track? {
    val list = playlist.items.map { it.track }
    if (!graph.settings.value.detectDuplicates || list.any { it.sameAs(track) }) return null
    return Dedupe.findOther(track, list)
}

fun addToPlaylist(graph: AppGraph, playlist: Playlist, tracks: List<Track>) {
    val added = graph.playlists.add(playlist.id, tracks)
    graph.messages.show(
        when {
            added > 0 -> "Zu „${playlist.name}“ hinzugefügt"
            tracks.size == 1 -> "„${tracks[0].title}“ ist schon in „${playlist.name}“"
            else -> "Die Songs sind schon in „${playlist.name}“"
        },
    )
}

@Composable
fun DuplicateDialog(playlist: Playlist, track: Track, other: Track, onAdd: () -> Unit, onClose: () -> Unit) = ConfirmDialog(
    "Ist schon drin",
    "„${track.title}“ ist schon in „${playlist.name}“ („${other.title}“, ${Dedupe.sourceLabel(other.source)}).",
    "Trotzdem hinzufügen", onAdd, onClose,
)

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    containerColor = colors.surface,
    title = { Text(title) },
    text = { Text(text) },
    dismissButton = { TextButton(onClose) { Text("Abbrechen", color = colors.textDim) } },
    confirmButton = {
        TextButton({
            onClose()
            onConfirm()
        }) { Text(confirm) }
    },
)

@Composable
fun RenameDialog(playlist: Playlist, onRename: (String) -> Unit, onClose: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(playlist.name) }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = colors.surface,
        title = { Text("Playlist umbenennen") },
        text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
        dismissButton = { TextButton(onClose) { Text("Abbrechen", color = colors.textDim) } },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                onClose()
                onRename(name)
            }) { Text("Speichern") }
        },
    )
}
