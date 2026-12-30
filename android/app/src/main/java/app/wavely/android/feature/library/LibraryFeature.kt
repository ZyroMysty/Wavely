package app.wavely.android.feature.library

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.navigation.Nav
import app.wavely.android.youtube.LIKED_ID
import app.wavely.android.youtube.NewPlaylistDialog
import app.wavely.android.youtube.YtLoginState

/** Bibliothek: Playlists, Alben und Likes von YouTube Music, dazu der Verlauf dieses Geräts */
object LibraryFeature : Feature {
    override val screens = listOf(
        Screen("library") { graph, nav, _ -> LibraryScreen(graph, nav) },
        Screen("history") { graph, nav, _ -> HistoryScreen(graph, nav) },
    )
}

@Composable
private fun LibraryScreen(graph: AppGraph, nav: Nav) {
    val login by graph.ytLogin.state.collectAsStateWithLifecycle()
    var creating by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TopBar("Bibliothek", null) {
            if (login == YtLoginState.LOGGED_IN) IconButton({ creating = true }) { Icon(Icons.Plus, "Neue Playlist", tint = colors.text) }
        }
        if (login != YtLoginState.LOGGED_IN) {
            ListRow(Icons.History, "Verlauf", "Zuletzt gehört auf diesem Gerät", onClick = { nav.go("history") })
            Notice(
                Icons.YouTube,
                if (login == YtLoginState.EXPIRED) "Anmeldung abgelaufen" else "Deine Musik von YouTube Music",
                if (login == YtLoginState.EXPIRED) "Melde dich neu an, dann ist deine Bibliothek wieder da." else "Melde dich an, um deine Playlists, Alben und Lieblingssongs zu sehen.",
                action = "Bei YouTube Music anmelden",
            ) { nav.go("youtube/login") }
            return@Column
        }
        val model = rememberLoad("library") { graph.youtube.library() }
        LoadContent(model) { library ->
            LazyVerticalGrid(GridCells.Adaptive(148.dp), contentPadding = PaddingValues(10.dp, 0.dp, 10.dp, 24.dp)) {
                val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
                item(span = full) {
                    Column {
                        ListRow(Icons.Heart, "Musik, die ich mag", tint = colors.accent, onClick = { nav.collection("playlist", LIKED_ID) })
                        ListRow(Icons.History, "Verlauf", "Zuletzt gehört auf diesem Gerät", onClick = { nav.go("history") })
                    }
                }
                if (library.playlists.isNotEmpty()) item(span = full) { SectionTitle("Playlists") }
                items(library.playlists) { p -> Tile(p.title, p.subtitle, p.artworkUrl, { nav.collection(p) }, icon = Icons.Queue) }
                if (library.albums.isNotEmpty()) item(span = full) { SectionTitle("Alben") }
                items(library.albums) { a -> Tile(a.title, a.subtitle, a.artworkUrl, { nav.collection(a) }) }
                if (library.playlists.isEmpty() && library.albums.isEmpty()) {
                    item(span = full) { Notice(Icons.Library, "Noch nichts gespeichert", "Playlists und Alben, die du bei YouTube Music speicherst, erscheinen hier.") }
                }
            }
        }
        if (creating) NewPlaylistDialog(graph, emptyList(), onDone = { model.reload(quiet = true) }) { creating = false }
    }
}

@Composable
private fun HistoryScreen(graph: AppGraph, nav: Nav) {
    val entries by graph.history.entries.collectAsStateWithLifecycle()
    val player by graph.player.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar("Verlauf", nav::back)
        if (entries.isEmpty()) return@Column Notice(Icons.History, "Noch nichts gehört", "Hier stehen die Songs, die du auf diesem Gerät gehört hast.")
        LazyColumn(contentPadding = listPadding) {
            itemsIndexed(entries) { i, e ->
                TrackRow(e.track, { graph.player.playList(entries.map { it.track }, i) }, { nav.showMenu(e.track) }, playing = player.track?.sameAs(e.track) == true)
            }
        }
    }
}
