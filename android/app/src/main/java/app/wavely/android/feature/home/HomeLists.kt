package app.wavely.android.feature.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.feature.browse.CollectionHeader
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.YtCollection

internal fun songCount(n: Int) = if (n == 1) "1 Song" else "$n Songs"

@Composable
fun MixScreen(graph: AppGraph, nav: Nav, home: HomeState, index: Int) {
    val mixes by home.mixes.collectAsStateWithLifecycle()
    val mix = mixes.mixes.getOrNull(index)
    if (mix == null) {
        SongList(graph, nav, "Tagesmix", null, null, emptyList(), PlayContext("", "", ""), "Diesen Mix gibt es nicht mehr – auf der Startseite warten neue.", Icons.Music)
    } else {
        val from = PlayContext("mix:${mixes.day}:$index", mix.title, "Mix", mix.art)
        SongList(graph, nav, "Tagesmix", mix.title, mix.subtitle, mix.tracks, from, "", Icons.Music)
    }
}

@Composable
fun AutoScreen(graph: AppGraph, nav: Nav, home: HomeState, id: String) {
    val saved by home.auto.collectAsStateWithLifecycle()
    val auto = AutoPlaylist.find(id) ?: return
    val tracks = saved.lists[id]?.tracks.orEmpty()
    val from = PlayContext("auto:$id", auto.title, "Automatische Playlist", tracks.firstNotNullOfOrNull { it.artworkUrl })
    SongList(graph, nav, "Automatische Playlist", auto.title, auto.description, tracks, from, auto.emptyHint, auto.icon)
}

@Composable
private fun SongList(graph: AppGraph, nav: Nav, kind: String, title: String?, subtitle: String?, tracks: List<Track>, from: PlayContext, empty: String, icon: ImageVector) {
    val player by graph.player.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar(kind, nav::back) {
            val songs = tracks.filter { it.source == Track.YOUTUBE }
            if (songs.isNotEmpty() && graph.youtube.loggedIn) {
                IconButton({ nav.pickPlaylist(songs) }) { Icon(Icons.PlaylistAdd, "Als Playlist speichern", tint = colors.text) }
            }
        }
        LazyColumn(contentPadding = listPadding) {
            if (title != null) item {
                CollectionHeader(
                    YtCollection("playlist", from.key, title, subtitle, from.art), tracks,
                    { graph.player.playList(tracks, from = from) }, { graph.player.playShuffled(tracks, from) },
                )
            }
            if (tracks.isEmpty()) item { Notice(icon, "Noch leer", empty) }
            itemsIndexed(tracks) { i, track ->
                TrackRow(track, { graph.player.playList(tracks, i, from) }, { nav.showMenu(track) }, playing = player.track?.sameAs(track) == true)
            }
        }
    }
}
