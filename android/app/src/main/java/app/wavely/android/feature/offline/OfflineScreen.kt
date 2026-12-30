package app.wavely.android.feature.offline

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SecondaryButton
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TileRow
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.feature.browse.CollectionHeader
import app.wavely.android.feature.playlists.ConfirmDialog
import app.wavely.android.feature.playlists.Menu
import app.wavely.android.feature.playlists.MenuEntry
import app.wavely.android.feature.playlists.songs
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.YtCollection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun OfflineScreen(graph: AppGraph, nav: Nav) {
    val index by graph.offline.state.collectAsStateWithLifecycle()
    val player by graph.player.state.collectAsStateWithLifecycle()
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val tracks = remember(index.done) { index.tracks.values.filter { it.done }.map { it.track }.sortedBy { it.title.lowercase() } }
    val space by produceState("", index.done) {
        val (used, free) = withContext(Dispatchers.IO) { graph.offline.usedBytes() to graph.offline.freeBytes }
        fun size(bytes: Long) = Formatter.formatShortFileSize(graph.app, bytes)
        value = "${size(used)} belegt · ${size(free)} frei"
    }
    var clearing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TopBar("Offline-Songs", nav::back) {
            if (index.tracks.isNotEmpty()) Menu(listOf(MenuEntry("Alle entfernen", Icons.Trash) { clearing = true }))
        }
        LazyColumn(contentPadding = listPadding) {
            item { ListRow(Icons.Downloaded, songs(tracks.size), space) }
            if (index.pending.isNotEmpty()) item { PendingRow(graph, index) }
            if (tracks.isEmpty() && index.pending.isEmpty()) {
                item { Notice(Icons.Download, "Noch nichts gespeichert", "Speichere Songs, Alben und Playlists über „Offline speichern“ – dann laufen sie auch ohne Internet.") }
            }
            if (tracks.isNotEmpty()) {
                item {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton("Abspielen", { graph.player.playList(tracks) }, Modifier.weight(1f), Icons.Play)
                        SecondaryButton("Zufall", { graph.player.playShuffled(tracks) }, Modifier.weight(1f), Icons.Shuffle)
                    }
                }
            }
            if (index.collections.isNotEmpty()) {
                item { SectionTitle("Playlists und Alben") }
                item {
                    TileRow(index.collections) { c, m ->
                        Tile(c.title, songs(c.trackIds.size), c.artworkUrl, { nav.collection("offline", c.id) }, m, icon = if (c.kind == "album") Icons.Album else Icons.Queue)
                    }
                }
            }
            if (tracks.isNotEmpty()) item { SectionTitle("Alle Songs") }
            itemsIndexed(tracks, key = { _, t -> t.key }) { i, t ->
                TrackRow(t, { graph.player.playList(tracks, i) }, { nav.showMenu(t) }, playing = player.track?.sameAs(t) == true)
            }
            item {
                SectionTitle("Herunterladen")
                ListRow(null, "Nur im WLAN", "Spart mobiles Datenvolumen", onClick = { graph.settings.update { it.copy(downloadWifiOnly = !it.downloadWifiOnly) } }) {
                    Switch(settings.downloadWifiOnly, { on -> graph.settings.update { it.copy(downloadWifiOnly = on) } }, Modifier.padding(start = 12.dp))
                }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Tonqualität", color = colors.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("low" to "Platzsparend", "high" to "Hoch").forEach { (value, label) ->
                            FilterChip((settings.downloadQuality == "low") == (value == "low"), { graph.settings.update { it.copy(downloadQuality = value) } }, { Text(label) })
                        }
                    }
                }
            }
        }
    }
    if (clearing) {
        ConfirmDialog("Alle Offline-Songs entfernen?", "${songs(tracks.size)} werden von diesem Handy gelöscht. Deine Playlists bleiben.", "Entfernen", {
            graph.offline.clear()
            OfflineWorker.cancel(graph.app)
        }) { clearing = false }
    }
}

/** Was gerade lädt oder worauf es wartet */
@Composable
private fun PendingRow(graph: AppGraph, index: OfflineIndex) {
    val downloader = OfflineFeature.downloader
    val running by downloader.running.collectAsStateWithLifecycle()
    val progress by downloader.progress.collectAsStateWithLifecycle()
    val online by graph.device.online.collectAsStateWithLifecycle()
    val wifi by graph.device.unmetered.collectAsStateWithLifecycle()
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val waiting = when {
        running -> progress.keys.firstNotNullOfOrNull { index.tracks[it]?.title } ?: "Wird vorbereitet…"
        !online -> "Wartet auf Internet"
        settings.downloadWifiOnly && !wifi -> "Wartet auf WLAN"
        else -> "Angehalten"
    }
    Column {
        ListRow(Icons.Download, "Noch ${songs(index.pending.size)}", waiting) {
            if (running) TextButton({ OfflineWorker.cancel(graph.app) }) { Text("Anhalten", color = colors.accent) }
            else if (waiting == "Angehalten") TextButton({ OfflineFeature.load(graph, restart = true) }) { Text("Weiter", color = colors.accent) }
            TextButton({ graph.offline.change { it.dropPending() } }) { Text("Verwerfen", color = colors.textDim) }
        }
        progress.values.maxOrNull()?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = colors.accent) }
    }
}

@Composable
fun OfflineCollectionScreen(graph: AppGraph, nav: Nav, id: String) {
    val index by graph.offline.state.collectAsStateWithLifecycle()
    val player by graph.player.state.collectAsStateWithLifecycle()
    val c = index.collection(id)
    Column(Modifier.fillMaxSize()) {
        TopBar("Offline gespeichert", nav::back) {
            if (c != null) {
                Menu(listOf(MenuEntry("Offline entfernen", Icons.Trash) {
                    nav.back()
                    graph.offline.change { it.removeCollection(id) }
                    graph.messages.show("Offline-Songs entfernt")
                }))
            }
        }
        if (c == null) return@Column Notice(Icons.Download, "Nicht mehr gespeichert", null)
        val saved = index.tracksOf(c)
        val tracks = saved.filter { it.done }.map { it.track }
        val from = PlayContext("${c.kind}/${c.id}", c.title, if (c.kind == "album") "Album" else "Playlist", c.artworkUrl)
        LazyColumn(contentPadding = listPadding) {
            item {
                val missing = saved.size - tracks.size
                val info = YtCollection(c.id, c.kind, c.title, if (missing > 0) "$missing noch zu laden" else c.subtitle, c.artworkUrl)
                CollectionHeader(info, tracks, { graph.player.playList(tracks, from = from) }, { graph.player.playShuffled(tracks, from) })
            }
            itemsIndexed(tracks) { i, t -> TrackRow(t, { graph.player.playList(tracks, i, from) }, { nav.showMenu(t) }, playing = player.track?.sameAs(t) == true) }
        }
    }
}

/** Zeile unter dem Kopf einer Playlist oder eines Albums: speichern, Fortschritt, entfernen */
@Composable
fun OfflineRow(graph: AppGraph, collection: OfflineCollection, tracks: List<Track>) {
    val index by graph.offline.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    val saved = index.collection(collection.id)
    if (saved == null) {
        ListRow(Icons.Download, "Offline speichern", onClick = { OfflineFeature.save(graph, tracks, collection) })
        return
    }
    val done = saved.trackIds.count { it in index.done }
    val all = done == saved.trackIds.size
    ListRow(
        if (all) Icons.Downloaded else Icons.Download,
        if (all) "Offline gespeichert" else "Wird offline gespeichert",
        if (all) null else "$done von ${saved.trackIds.size}",
        tint = if (all) colors.accent else colors.text,
        onClick = { removing = true },
    )
    if (removing) {
        ConfirmDialog("Offline-Songs entfernen?", "„${saved.title}“ läuft danach nur noch mit Internet.", "Entfernen", { graph.offline.change { it.removeCollection(saved.id) } }) { removing = false }
    }
}
