package app.wavely.android.feature.recap

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.store.Play
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Tile
import app.wavely.android.core.ui.TileRow
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.navigation.Nav
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Ergebnis zu einem Zeitraum ([stats] = `null`: nichts gehört) */
private class Recap(val range: Range, val plays: List<Play>, val stats: Stats?)

@Composable
internal fun RecapScreen(graph: AppGraph, nav: Nav) {
    var range by rememberSaveable { mutableStateOf(Range.WEEK) }
    var story by rememberSaveable { mutableStateOf(false) }
    val version by graph.plays.version.collectAsStateWithLifecycle()
    val recap by produceState<Recap?>(null, range, version) {
        val current = RecapFeature.recorder.current
        val wanted = range
        value = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val plays = graph.plays.load() + listOfNotNull(current)
            Recap(wanted, plays, Stats.compute(plays, Period.of(wanted, now, localOffset(now)), localOffset(now)))
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("Dein Rückblick", nav::back)
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Range.entries.forEach { r -> FilterChip(range == r, { range = r }, { Text(r.label) }) }
        }
        val now = recap?.takeIf { it.range == range } ?: return@Column Loading()
        val stats = now.stats
        if (stats == null) {
            Notice(Icons.Insights, "Noch keine Daten", "Wavely zählt jeden Song, den du mindestens 10 Sekunden hörst. Für diesen Zeitraum ist noch nichts dabei.")
        } else {
            Content(graph, nav, range, stats) { story = true }
        }
        if (story) StoryDialog(graph, now.plays, range.forStory) { story = false }
    }
}

@Composable
private fun Content(graph: AppGraph, nav: Nav, range: Range, stats: Stats, openStory: () -> Unit) {
    val player by graph.player.state.collectAsStateWithLifecycle()
    val top = remember(stats) { stats.topSongs.take(10) }
    val tracks = remember(top) { top.map { it.play.toTrack() } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
        item {
            PrimaryButton(if (range == Range.WEEK) "Story ansehen (30 Tage)" else "Story ansehen", openStory, Modifier.fillMaxWidth().padding(16.dp, 12.dp), Icons.Play)
        }
        item { Numbers(stats) }
        item { SectionTitle("Top-Songs") }
        itemsIndexed(top) { i, song ->
            TrackRow(tracks[i], { graph.player.playList(tracks, i) }, { nav.showMenu(tracks[i]) }, playing = player.track?.sameAs(tracks[i]) == true) {
                Text("${formatNumber(song.plays.toLong())}×", color = colors.textDim, fontSize = 14.sp)
            }
        }
        if (stats.topArtists.isNotEmpty()) {
            item { SectionTitle("Top-Künstler") }
            item {
                TileRow(stats.topArtists.take(10), 128.dp) { a, m ->
                    Tile(a.name, "${formatNumber(a.seconds / 60)} Min. · ${plural(a.songs.toLong(), "Song", "Songs")}", a.art, { openArtist(graph, nav, a.name) }, m, round = true, icon = Icons.Person)
                }
            }
        }
        item { SectionTitle("Wann du hörst") }
        item { Text(whenText(stats), Modifier.padding(horizontal = 16.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp) }
        item { Bars(stats.hours, stats.peakHour, { if (it % 6 == 0) "$it" else "" }, { "$it Uhr" }) }
        item {
            val days = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag")
            Bars(stats.weekdays, stats.peakDay, { days[it].take(2) }, { days[it] })
        }
        item { SectionTitle("Woher deine Musik kommt") }
        item {
            Column {
                stats.sources.forEach { (src, seconds) -> ListRow(null, sourceName(src), "${percent(seconds, stats.seconds)} · ${formatNumber(seconds / 60)} Min.") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Numbers(stats: Stats) {
    val list = listOf(
        stats.minutes to "Minuten Musik",
        stats.topSongs.size.toLong() to "verschiedene Songs",
        stats.topArtists.size.toLong() to "Künstler",
        stats.streak.toLong() to if (stats.streak == 1) "Tag am Stück" else "Tage am Stück",
    )
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp), Arrangement.spacedBy(10.dp), maxItemsInEachRow = 2) {
        list.forEach { (value, label) -> NumberTile(value, label, Modifier.weight(1f)) }
    }
}

@Composable
fun NumberTile(value: Long, label: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(colors.surface).padding(14.dp, 12.dp).semantics(mergeDescendants = true) { }) {
        Text(formatNumber(value), color = colors.text, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = colors.textDim, fontSize = 13.sp, lineHeight = 17.sp)
    }
}

/** Balken mit Minuten; Antippen zeigt den genauen Wert, am Anfang den höchsten */
@Composable
private fun Bars(seconds: LongArray, peak: Int, label: (Int) -> String, name: (Int) -> String) {
    var selected by remember(seconds) { mutableIntStateOf(peak) }
    val max = seconds.max().coerceAtLeast(1)
    fun value(i: Int) = "${name(i)} · ${formatNumber(seconds[i] / 60)} Min."
    Column(Modifier.padding(horizontal = 16.dp).padding(top = 14.dp)) {
        Text(value(selected), color = colors.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Row(Modifier.fillMaxWidth().height(96.dp).padding(top = 6.dp)) {
            seconds.forEachIndexed { i, s ->
                Box(
                    Modifier.weight(1f).fillMaxHeight().selectable(i == selected) { selected = i }.semantics { contentDescription = value(i) },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 1.dp).fillMaxHeight(s.toFloat() / max).heightIn(min = 2.dp)
                            .background(if (i == selected) colors.accent else colors.accent.copy(alpha = 0.4f), RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            seconds.indices.forEach { i ->
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(label(i), color = colors.textDim, fontSize = 11.sp, maxLines = 1, softWrap = false, overflow = androidx.compose.ui.text.style.TextOverflow.Visible)
                }
            }
        }
    }
}

/** Die Hörstatistik kennt nur Namen: Seite des Künstlers erst suchen */
private fun openArtist(graph: AppGraph, nav: Nav, name: String) {
    graph.scope.launch {
        try {
            val found = graph.youtube.search(name).artists
            val artist = found.firstOrNull { it.name.equals(name, true) } ?: found.firstOrNull()
            if (artist != null) nav.artist(artist.id) else graph.messages.show("„$name“ wurde bei YouTube Music nicht gefunden")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            graph.messages.problem("Der Künstler ließ sich nicht öffnen", e)
        }
    }
}
