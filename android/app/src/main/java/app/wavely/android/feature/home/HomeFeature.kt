package app.wavely.android.feature.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.R
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TileRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.features
import app.wavely.android.navigation.Nav

/**
 * Startseite. Weitere Abschnitte (Tagesmixe, Stimmungen, Neues von deinen Künstlern) nach
 * `native/src/home.rs` kommen hier dazu; andere Funktionen melden ihre über `homeSection` an.
 */
object HomeFeature : Feature {
    override val screens = listOf(Screen("home") { graph, nav, _ -> HomeScreen(graph, nav) })
}

@Composable
private fun HomeScreen(graph: AppGraph, nav: Nav) {
    val model = rememberLoad("home") { graph.youtube.home() }
    val history by graph.history.entries.collectAsStateWithLifecycle()
    val recent = history.map { it.track }.distinctBy { it.key }.take(15)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
        item {
            Row(Modifier.statusBarsPadding().padding(start = 16.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.logo_mark), null, Modifier.height(22.dp).width(57.dp))
                Spacer(Modifier.width(10.dp))
                Text("Wavely", color = colors.text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
        }
        features.forEach { f -> f.homeSection?.let { section -> item { section(graph, nav) } } }
        if (recent.isNotEmpty()) {
            item { SectionTitle("Zuletzt gehört", action = "Verlauf") { nav.go("history") } }
            item { Songs(graph, recent) }
        }
        item {
            LoadContent(model) { home ->
                androidx.compose.foundation.layout.Column {
                    if (home.top.isNotEmpty()) {
                        SectionTitle("Charts Deutschland")
                        Songs(graph, home.top)
                    }
                    if (home.trending.isNotEmpty()) {
                        SectionTitle("Gerade im Trend")
                        Songs(graph, home.trending)
                    }
                    if (home.newAlbums.isNotEmpty()) {
                        SectionTitle("Neue Alben")
                        TileRow(home.newAlbums) { a, m -> Tile(a.title, a.subtitle, a.artworkUrl, { nav.collection(a) }, m) }
                    }
                    if (home.artists.isNotEmpty()) {
                        SectionTitle("Beliebte Künstler")
                        TileRow(home.artists, 116.dp) { a, m -> Tile(a.name, null, a.imageUrl, { nav.artist(a.id) }, m, round = true, icon = Icons.Person) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Songs(graph: AppGraph, tracks: List<Track>) = TileRow(tracks) { t, m ->
    Tile(t.title, t.artist, t.artworkUrl, { graph.player.playList(tracks, tracks.indexOf(t)) }, m, icon = Icons.Music)
}
