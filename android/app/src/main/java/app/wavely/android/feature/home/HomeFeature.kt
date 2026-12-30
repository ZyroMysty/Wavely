package app.wavely.android.feature.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.R
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.Settings
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TileRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.formatTime
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.feature.offline.OfflineHint
import app.wavely.android.features
import app.wavely.android.navigation.Nav

/**
 * Startseite nach `native/src/home.rs`: Stimmungen, Weiterhören, Tagesmixe, Neues von deinen Künstlern,
 * automatische Playlists, dann die Charts. Andere Funktionen melden ihre Abschnitte über `homeSection` an.
 */
object HomeFeature : Feature {
    private lateinit var home: HomeState

    override val screens = listOf(
        Screen("home") { graph, nav, _ -> HomeScreen(graph, nav, home) },
        Screen("mix/{index}") { graph, nav, args -> MixScreen(graph, nav, home, args("index").toIntOrNull() ?: 0) },
        Screen("auto/{id}") { graph, nav, args -> AutoScreen(graph, nav, home, args("id")) },
    )

    override fun start(graph: AppGraph) {
        home = HomeState(graph).also { it.start() }
    }
}

@Composable
private fun HomeScreen(graph: AppGraph, nav: Nav, home: HomeState) {
    val charts = rememberLoad("home") { graph.youtube.home() }
    val s by graph.settings.state.collectAsStateWithLifecycle()
    var options by remember { mutableStateOf(false) }
    // Auch wenn die App am nächsten Tag nur wieder nach vorn kommt
    LifecycleResumeEffect(s.homeMixes, s.homeReleases, s.homeAuto) {
        home.refresh()
        onPauseOrDispose {}
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
        item {
            Row(Modifier.statusBarsPadding().padding(start = 16.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.logo_mark), null, Modifier.height(22.dp).width(57.dp))
                Spacer(Modifier.width(10.dp))
                Text("Wavely", color = colors.text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
        }
        item { OfflineHint(graph, nav) }
        item { Moods(s, home) { options = true } }
        if (s.homeContinue) item { Continue(graph, nav, home) }
        if (s.homeMixes) item { Mixes(nav, home) }
        if (s.homeReleases) item { NewReleases(nav, home) }
        if (s.homeAuto) item { AutoLists(nav, home) }
        features.forEach { f -> f.homeSection?.let { section -> item { section(graph, nav) } } }
        item {
            LoadContent(charts) { page ->
                Column {
                    if (page.top.isNotEmpty()) {
                        SectionTitle("Charts Deutschland")
                        Songs(graph, page.top)
                    }
                    if (page.trending.isNotEmpty()) {
                        SectionTitle("Gerade im Trend")
                        Songs(graph, page.trending)
                    }
                    if (page.newAlbums.isNotEmpty()) {
                        SectionTitle("Neue Alben")
                        TileRow(page.newAlbums) { a, m -> Tile(a.title, a.subtitle, a.artworkUrl, { nav.collection(a) }, m) }
                    }
                    if (page.artists.isNotEmpty()) {
                        SectionTitle("Beliebte Künstler")
                        TileRow(page.artists, 116.dp) { a, m -> Tile(a.name, null, a.imageUrl, { nav.artist(a.id) }, m, round = true, icon = Icons.Person) }
                    }
                }
            }
        }
    }
    if (options) OptionsSheet(graph) { options = false }
}

@Composable
private fun Songs(graph: AppGraph, tracks: List<Track>) = TileRow(tracks) { t, m ->
    Tile(t.title, t.artist, t.artworkUrl, { graph.player.playList(tracks, tracks.indexOf(t)) }, m, icon = Icons.Music)
}

@Composable
private fun Moods(s: Settings, home: HomeState, onOptions: () -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Mood.entries.filter { it.id in s.homeMoods }.forEach { m -> AssistChip({ home.play(m) }, { Text(m.label) }) }
        AssistChip(onOptions, { Text("Anpassen") }, leadingIcon = { Icon(Icons.Settings, null, Modifier.size(18.dp), tint = colors.textDim) })
    }
}

private class ContinueTile(val title: String, val subtitle: String?, val art: String?, val play: () -> Unit)

/** Laufender Song, dann die letzten Listen, dann einzelne Songs aus dem Verlauf */
@Composable
private fun Continue(graph: AppGraph, nav: Nav, home: HomeState) {
    val state by graph.player.state.collectAsStateWithLifecycle()
    val lists by home.recents.lists.collectAsStateWithLifecycle()
    val history by graph.history.entries.collectAsStateWithLifecycle()
    val current = state.track
    val tiles = remember(current, state.from, state.playing, lists, history) {
        val shown = HashSet<String>()
        buildList {
            // Gehört der Song zur ersten Liste, macht deren Kachel dasselbe
            if (current != null && (state.from == null || state.from?.key != lists.firstOrNull()?.key)) {
                val at = graph.player.position.value
                shown += current.key
                add(ContinueTile(current.title, if (at >= 5 && !state.playing) "Weiter bei ${formatTime(at)}" else current.artist, current.artworkUrl) { graph.player.play() })
            }
            for (list in lists.take(MAX_TILES - size)) {
                val track = list.current ?: continue
                shown += track.key
                add(ContinueTile(list.title, "${list.subtitle} · ${track.title}", list.art ?: track.artworkUrl) { home.recents.resume(list) })
            }
            for ((track) in history) {
                if (size >= MAX_TILES) break
                if (shown.add(track.key)) add(ContinueTile(track.title, track.artist, track.artworkUrl) { graph.player.playList(listOf(track)) })
            }
        }
    }
    if (tiles.isEmpty()) return
    Column {
        SectionTitle("Weiterhören", action = "Verlauf") { nav.go("history") }
        TileRow(tiles) { t, m -> Tile(t.title, t.subtitle, t.art, t.play, m, icon = Icons.Music) }
    }
}

@Composable
private fun Mixes(nav: Nav, home: HomeState) {
    val mixes by home.mixes.collectAsStateWithLifecycle()
    if (mixes.mixes.isEmpty()) return
    Column {
        SectionTitle("Deine Tagesmixe")
        TileRow(mixes.mixes.withIndex().toList()) { (i, mix), m -> Tile(mix.title, mix.subtitle, mix.art, { nav.go("mix/$i") }, m) }
    }
}

@Composable
private fun NewReleases(nav: Nav, home: HomeState) {
    val releases by home.releases.collectAsStateWithLifecycle()
    val now = System.currentTimeMillis()
    val items = releases.recent(now)
    if (items.isEmpty()) return
    LaunchedEffect(releases) { home.releasesSeen() }
    Column {
        SectionTitle("Neu von deinen Künstlern")
        TileRow(items) { r, m -> Tile(r.title, r.subtitle(now), r.art, { nav.collection("album", r.id) }, m) }
    }
}

@Composable
private fun AutoLists(nav: Nav, home: HomeState) {
    val saved by home.auto.collectAsStateWithLifecycle()
    val lists = AutoPlaylist.entries.mapNotNull { a -> saved.lists[a.id]?.takeIf { it.songs.size >= a.minSongs }?.let { a to it } }
    if (lists.isEmpty()) return
    Column {
        SectionTitle("Automatische Playlists")
        TileRow(lists) { (a, built), m -> Tile(a.title, songCount(built.songs.size), built.tracks.firstNotNullOfOrNull { it.artworkUrl }, { nav.go("auto/${a.id}") }, m, icon = a.icon) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OptionsSheet(graph: AppGraph, onClose: () -> Unit) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = colors.surface) {
        Column(Modifier.padding(bottom = 24.dp)) { HomeOptions(graph) }
    }
}

private const val MAX_TILES = 8
