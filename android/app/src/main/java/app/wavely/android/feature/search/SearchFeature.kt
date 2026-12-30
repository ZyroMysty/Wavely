package app.wavely.android.feature.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.LoadContent
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.TrackRow
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.core.ui.rememberLoad
import app.wavely.android.navigation.Nav
import app.wavely.android.youtube.YtArtistCard
import app.wavely.android.youtube.YtCollection
import app.wavely.android.youtube.YtSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Suche bei YouTube Music */
object SearchFeature : Feature {
    override val screens = listOf(Screen("search") { graph, nav, _ -> SearchScreen(graph, nav) })
}

private const val RECENT = "searches.json"

private enum class Kind(val label: String) { ALL("Alles"), SONGS("Songs"), ARTISTS("Künstler"), ALBUMS("Alben"), PLAYLISTS("Playlists") }

@Composable
private fun SearchScreen(graph: AppGraph, nav: Nav) {
    var text by rememberSaveable { mutableStateOf("") }
    // Abgeschickte Suche; leer = noch am Tippen
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(Kind.ALL) }
    var recent by remember { mutableStateOf(graph.files.read<List<String>>(RECENT).orEmpty()) }
    var suggestions by remember { mutableStateOf(emptyList<String>()) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    fun saveRecent(list: List<String>) {
        recent = list
        graph.files.write(RECENT, list)
    }

    fun search(value: String) {
        val q = value.trim()
        if (q.isEmpty()) return
        text = q
        query = q
        kind = Kind.ALL
        focus.clearFocus()
        keyboard?.hide()
        saveRecent((listOf(q) + recent.filter { !it.equals(q, true) }).take(12))
    }

    LaunchedEffect(text, query) {
        if (query.isNotEmpty() || text.isBlank()) {
            suggestions = emptyList()
            return@LaunchedEffect
        }
        delay(250)
        try {
            suggestions = graph.youtube.suggestions(text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Vorschläge sind nur eine Hilfe
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        SearchField(
            text,
            onChange = {
                text = it
                query = ""
            },
            onSearch = { search(text) },
        )
        when {
            query.isNotEmpty() -> {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Kind.entries.forEach { k -> FilterChip(kind == k, { kind = k }, { Text(k.label) }) }
                }
                val q = query
                LoadContent(rememberLoad("search:$q") { graph.youtube.search(q) }) { Results(graph, nav, it, kind) { k -> kind = k } }
            }
            text.isNotBlank() -> LazyColumn {
                items(suggestions) { s -> ListRow(Icons.Search, s, onClick = { search(s) }) }
            }
            recent.isEmpty() -> Notice(Icons.Search, "Was möchtest du hören?", "Suche nach Songs, Künstlern, Alben oder Playlists.")
            else -> LazyColumn(contentPadding = listPadding) {
                item { SectionTitle("Letzte Suchen", action = "Löschen") { saveRecent(emptyList()) } }
                items(recent) { s -> ListRow(Icons.History, s, onClick = { search(s) }) }
            }
        }
    }
}

@Composable
private fun SearchField(text: String, onChange: (String) -> Unit, onSearch: () -> Unit) {
    Row(
        Modifier.padding(16.dp, 12.dp, 16.dp, 8.dp).fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp)).background(colors.surface2).padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Search, null, Modifier.size(22.dp), tint = colors.textDim)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty()) Text("Songs, Künstler, Alben …", color = colors.textDim, fontSize = 16.sp)
            BasicTextField(
                text, onChange, Modifier.fillMaxWidth().semantics { contentDescription = "Suche" },
                textStyle = TextStyle(color = colors.text, fontSize = 16.sp), singleLine = true, cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            )
        }
        if (text.isNotEmpty()) IconButton({ onChange("") }) { Icon(Icons.Close, "Eingabe löschen", Modifier.size(20.dp), tint = colors.textDim) }
    }
}

@Composable
private fun Results(graph: AppGraph, nav: Nav, found: YtSearch, kind: Kind, select: (Kind) -> Unit) {
    if (found.isEmpty) return Notice(Icons.Search, "Nichts gefunden", "Versuch es mit einer anderen Schreibweise.")
    val player by graph.player.state.collectAsStateWithLifecycle()

    fun LazyListScope.head(k: Kind, size: Int, shown: Int) {
        if (kind == Kind.ALL && size > 0) item { SectionTitle(k.label, action = if (size > shown) "Mehr" else null) { select(k) } }
    }

    fun LazyListScope.songs(list: List<Track>, limit: Int) {
        if (kind != Kind.ALL && kind != Kind.SONGS) return
        val shown = if (kind == Kind.ALL) list.take(limit) else list
        head(Kind.SONGS, list.size, shown.size)
        itemsIndexed(shown) { i, t ->
            TrackRow(t, { graph.player.playList(list, i) }, { nav.showMenu(t) }, playing = player.track?.sameAs(t) == true)
        }
    }

    fun LazyListScope.artists(list: List<YtArtistCard>, limit: Int) {
        if (kind != Kind.ALL && kind != Kind.ARTISTS) return
        val shown = if (kind == Kind.ALL) list.take(limit) else list
        head(Kind.ARTISTS, list.size, shown.size)
        items(shown) { a -> ResultRow(a.name, null, a.imageUrl, round = true) { nav.artist(a.id) } }
    }

    fun LazyListScope.collections(k: Kind, list: List<YtCollection>, limit: Int) {
        if (kind != Kind.ALL && kind != k) return
        val shown = if (kind == Kind.ALL) list.take(limit) else list
        head(k, list.size, shown.size)
        items(shown) { c -> ResultRow(c.title, c.subtitle, c.artworkUrl, round = false) { nav.collection(c) } }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
        songs(found.tracks, 6)
        artists(found.artists, 3)
        collections(Kind.ALBUMS, found.albums, 4)
        collections(Kind.PLAYLISTS, found.playlists, 4)
        if (kind != Kind.ALL && listOf(found.tracks, found.artists, found.albums, found.playlists)[kind.ordinal - 1].isEmpty()) {
            item { Notice(Icons.Search, "Keine ${kind.label} gefunden", null) }
        }
    }
}

@Composable
private fun ResultRow(title: String, subtitle: String?, image: String?, round: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(image, Modifier.size(48.dp), px = 160, shape = if (round) CircleShape else RoundedCornerShape(8.dp), icon = if (round) Icons.Person else Icons.Album)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = colors.textDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Chevron, null, tint = colors.textDim)
    }
}
