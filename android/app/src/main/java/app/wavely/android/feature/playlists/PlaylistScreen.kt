package app.wavely.android.feature.playlists

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.TrackAction
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.feature.browse.CollectionHeader
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.offline.OfflineCollection
import app.wavely.android.feature.offline.OfflineRow
import app.wavely.android.feature.offline.offline
import app.wavely.android.feature.sharedplaylists.SharedAsk
import app.wavely.android.feature.sharedplaylists.SharedDialog
import app.wavely.android.feature.sharedplaylists.SharedInfo
import app.wavely.android.feature.sharedplaylists.addedByText
import app.wavely.android.feature.sharedplaylists.sharedMembers
import app.wavely.android.feature.sharedplaylists.sharedMenu
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.YtCollection

@Composable
fun PlaylistScreen(graph: AppGraph, nav: Nav, id: String) {
    val store = graph.playlists
    val all by store.state.collectAsStateWithLifecycle()
    val playlist = all[id]
    if (playlist == null) {
        Column(Modifier.fillMaxSize()) {
            TopBar("Playlist", nav::back)
            Notice(Icons.Queue, "Diese Playlist gibt es nicht mehr", null)
        }
        return
    }
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val player by graph.player.state.collectAsStateWithLifecycle()
    val offline by graph.offline.state.collectAsStateWithLifecycle()
    val sort = SortMode.parse(settings.listSort["wavely:$id"])
    val merge = settings.detectDuplicates && settings.mergeDuplicates
    val shown = remember(playlist.items, sort, merge) {
        val items = playlist.items
        (if (merge) Dedupe.merged(items.map { it.track }).map(items::get) else items).sortedFor(sort, Item::track, Item::addedAt)
    }
    val rows = rememberLazyListState()
    val reorder = remember(shown) { Reorder(rows, shown.map { it.id }) { item, after -> store.move(id, item, after) } }
    reorder.EdgeScroll()
    val byId = remember(shown) { shown.associateBy { it.id } }
    val movable = sort.field == null && all.canEdit(playlist) && shown.size > 1
    // Abspielen in der angezeigten Reihenfolge
    val tracks = remember(shown) { shown.map { it.track } }

    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<SharedAsk?>(null) }
    val me = all.me.uid
    val shared = playlist.shared
    val from = PlayContext("wavely/$id", playlist.name, "Playlist", playlist.artwork)
    val friends by FriendsFeature.service.state.collectAsStateWithLifecycle()
    val sharedEntries = sharedMenu(graph, playlist, me) { ask = it }

    Column(Modifier.fillMaxSize()) {
        TopBar(if (shared != null) "Gemeinsame Playlist" else "Wavely-Playlist", nav::back) {
            Menu(
                buildList {
                    addAll(sharedEntries)
                    if (tracks.isNotEmpty() && friends.friends.isNotEmpty()) {
                        add(MenuEntry("An Freund schicken", Icons.Share) {
                            FriendsFeature.pickFriend(nav, "„${playlist.name}“ schicken") { FriendsFeature.service.sendPlaylist(it, playlist.name, tracks) }
                        })
                    }
                    if (all.isMine(playlist)) {
                        add(MenuEntry("Umbenennen", Icons.Edit) { renaming = true })
                        add(MenuEntry("Löschen", Icons.Trash) { if (shared != null) ask = SharedAsk.Delete else deleting = true })
                    }
                },
            )
        }
        LazyColumn(Modifier.fillMaxSize(), rows, contentPadding = listPadding) {
            item(key = "head") {
                val hidden = playlist.items.size - shown.size
                val info = YtCollection(id, "wavely", playlist.name, if (hidden > 0) "$hidden doppelt ausgeblendet" else null, playlist.artwork)
                CollectionHeader(info, tracks, { graph.player.playList(graph.offline.playable(tracks), from = from) }, { graph.player.playShuffled(graph.offline.playable(tracks), from) })
            }
            if (shared != null) item(key = "shared") { SharedInfo(graph, shared, me) }
            if (tracks.isNotEmpty()) item(key = "offline") { OfflineRow(graph, OfflineCollection(id, OfflineCollection.WAVELY, playlist.name, artworkUrl = playlist.artwork), playlist.items.map { it.track }) }
            if (shown.isEmpty()) item(key = "empty") { Notice(Icons.Music, "Noch leer", "Füge Songs über ⋮ → „Zu Playlist hinzufügen“ hinzu.") }
            if (shown.size > 1) {
                item(key = "sort") {
                    SortButton(sort) { mode ->
                        graph.settings.update { s -> s.copy(listSort = if (mode.field == null) s.listSort - "wavely:$id" else s.listSort + ("wavely:$id" to mode.setting)) }
                    }
                }
            }
            items(reorder.order, key = { it }) { key ->
                val item = byId[key] ?: return@items
                val at = reorder.order.indexOf(key)
                TrackRow(
                    item.track,
                    onClick = { graph.player.playList(tracks, shown.indexOf(item), from) },
                    onMenu = {
                        nav.showMenu(item.track, if (all.canRemove(playlist, item)) listOf(TrackAction("Aus dieser Playlist entfernen", Icons.Trash) { remove(graph, playlist, item) }) else emptyList())
                    },
                    modifier = reorder.modifier(this, key).then(
                        if (!movable) Modifier else Modifier.semantics {
                            customActions = listOfNotNull(
                                CustomAccessibilityAction("Nach oben") { store.move(id, key, reorder.order.getOrNull(at - 2)) }.takeIf { at > 0 },
                                CustomAccessibilityAction("Nach unten") { store.move(id, key, reorder.order[at + 1]) }.takeIf { at < reorder.order.lastIndex },
                            )
                        },
                    ),
                    playing = player.track?.sameAs(item.track) == true,
                    note = addedByText(item, me),
                ) {
                    if (item.track.id in offline.done) Icon(Icons.Downloaded, "Offline gespeichert", Modifier.size(18.dp), tint = colors.textDim)
                    if (movable) reorder.Handle(key)
                }
            }
            if (shared != null) sharedMembers(playlist, shared, me) { ask = it }
        }
    }

    if (renaming) RenameDialog(playlist, { store.rename(id, it) }) { renaming = false }
    ask?.let { SharedDialog(graph, nav, playlist, it) { ask = null } }
    if (deleting) {
        ConfirmDialog("Playlist löschen?", "„${playlist.name}“ wird auf allen deinen Geräten gelöscht.", "Löschen", {
            nav.back()
            store.delete(id)
            graph.messages.show("Playlist gelöscht")
        }) { deleting = false }
    }
}

private fun remove(graph: AppGraph, playlist: Playlist, item: Item) {
    if (graph.playlists.remove(playlist.id, item.id)) graph.messages.show("Aus „${playlist.name}“ entfernt")
}

class MenuEntry(val label: String, val icon: ImageVector, val run: () -> Unit)

/** ⋮ mit den Aktionen der Seite */
@Composable
fun Menu(entries: List<MenuEntry>) {
    if (entries.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.More, "Mehr", tint = colors.text) }
        DropdownMenu(open, { open = false }, containerColor = colors.surface2) {
            entries.forEach { e ->
                DropdownMenuItem({ Text(e.label) }, {
                    open = false
                    e.run()
                }, leadingIcon = { Icon(e.icon, null, tint = colors.textDim) })
            }
        }
    }
}

/** Knopf mit der gewählten Sortierung; das Menü bleibt offen, damit sich danach die Richtung wählen lässt */
@Composable
private fun SortButton(mode: SortMode, set: (SortMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    @Composable
    fun Choice(label: String, on: Boolean, next: SortMode) =
        DropdownMenuItem({ Text(label) }, { set(next) }, trailingIcon = { if (on) Icon(Icons.Check, "Ausgewählt", tint = colors.accent) })
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton({ open = true }) {
                Icon(Icons.Sort, null, Modifier.size(20.dp), tint = colors.textDim)
                Spacer(Modifier.width(8.dp))
                Text(mode.label, color = colors.text)
            }
            DropdownMenu(open, { open = false }, containerColor = colors.surface2) {
                Choice("Eigene Reihenfolge", mode.field == null, SortMode())
                HorizontalDivider(color = colors.border)
                SortField.entries.forEach { f -> Choice(f.label, mode.field == f, mode.pick(f)) }
                mode.field?.let { f ->
                    HorizontalDivider(color = colors.border)
                    Choice(f.ascending, !mode.desc, mode.copy(desc = false))
                    Choice(f.descending, mode.desc, mode.copy(desc = true))
                }
            }
        }
    }
}
