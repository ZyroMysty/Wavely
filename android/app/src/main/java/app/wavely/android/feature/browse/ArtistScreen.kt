package app.wavely.android.feature.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SecondaryButton
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TileRow
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.YtCollection

@Composable
fun ArtistScreen(graph: AppGraph, nav: Nav, id: String) {
    val model = rememberLoad("artist:$id") { graph.youtube.artist(id) }
    val player by graph.player.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar("Künstler", nav::back)
        LoadContent(model) { artist ->
            val from = PlayContext("artist/$id", artist.name, "Künstler", artist.imageUrl)
            LazyColumn(contentPadding = listPadding) {
                item {
                    Box(Modifier.fillMaxWidth().height(220.dp)) {
                        Cover(artist.imageUrl, Modifier.fillMaxSize(), px = 1080, shape = RectangleShape, icon = Icons.Person)
                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to colors.bg)))
                        Text(
                            artist.name, Modifier.align(Alignment.BottomStart).padding(horizontal = 16.dp, vertical = 8.dp),
                            color = colors.text, fontSize = 32.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 36.sp,
                        )
                    }
                }
                if (artist.tracks.isNotEmpty()) {
                    item {
                        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PrimaryButton("Abspielen", { graph.player.playList(artist.tracks, from = from) }, Modifier.weight(1f), Icons.Play)
                            SecondaryButton("Zufall", { graph.player.playShuffled(artist.tracks, from) }, Modifier.weight(1f), Icons.Shuffle)
                        }
                    }
                    item {
                        val all = artist.allSongsPlaylistId
                        SectionTitle("Beliebte Songs", action = if (all != null) "Alle" else null) { all?.let { nav.collection("playlist", it) } }
                    }
                    itemsIndexed(artist.tracks) { i, track ->
                        TrackRow(track, { graph.player.playList(artist.tracks, i, from) }, { nav.showMenu(track) }, playing = player.track?.sameAs(track) == true)
                    }
                }
                collections("Alben", artist.albums, nav)
                collections("Singles und EPs", artist.singles, nav)
                collections("Playlists", artist.playlists, nav)
                if (artist.similar.isNotEmpty()) {
                    item { SectionTitle("Ähnliche Künstler") }
                    item { TileRow(artist.similar, 116.dp) { a, m -> Tile(a.name, null, a.imageUrl, { nav.artist(a.id) }, m, round = true, icon = Icons.Person) } }
                }
                artist.description?.let { text ->
                    item { SectionTitle("Über ${artist.name}") }
                    item { Text(text, Modifier.padding(horizontal = 16.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 21.sp, maxLines = 12, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.collections(title: String, list: List<YtCollection>, nav: Nav) {
    if (list.isEmpty()) return
    item { SectionTitle(title) }
    item { TileRow(list) { c, m -> Tile(c.title, c.subtitle, c.artworkUrl, { nav.collection(c) }, m) } }
}
