package app.wavely.android.navigation

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.colors
import app.wavely.android.features
import app.wavely.android.player.PlayContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Menü zu einem Song, von überall gleich; Funktionen ergänzen Einträge über `Feature.trackActions` */
@Composable
fun TrackMenuSheet(graph: AppGraph, nav: Nav, menu: TrackMenu) {
    val track = menu.track
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val liked by graph.likes.ids.collectAsStateWithLifecycle()

    fun close(then: () -> Unit) {
        scope.launch { sheet.hide() }.invokeOnCompletion {
            nav.closeMenu()
            then()
        }
    }

    val actions = buildList {
        add(TrackAction("Als Nächstes spielen", Icons.PlayNext) {
            graph.player.add(listOf(track), next = true)
            graph.messages.show("Wird als Nächstes gespielt")
        })
        add(TrackAction("Zur Warteschlange", Icons.AddQueue) {
            graph.player.add(listOf(track), next = false)
            graph.messages.show("Zur Warteschlange hinzugefügt")
        })
        if (graph.likes.canLike(track)) {
            val on = track.id in liked
            add(TrackAction(if (on) "Gefällt mir nicht mehr" else "Gefällt mir", if (on) Icons.Heart else Icons.HeartOutline) { graph.likes.toggle(track) })
        }
        if (graph.youtube.loggedIn) add(TrackAction("Zu YouTube-Playlist hinzufügen", Icons.PlaylistAdd) { it.pickPlaylist(listOf(track)) })
        if (track.source != Track.LOCAL) add(TrackAction("Radio starten", Icons.Radio) { startRadio(graph, track) })
        features.forEach { addAll(it.trackActions(graph, track)) }
        track.artists.filter { it.id != null }.take(3).forEach { a -> add(TrackAction("Zu ${a.name}", Icons.Person) { it.artist(a.id!!) }) }
        track.albumId?.takeIf { track.source == Track.YOUTUBE }?.let { id -> add(TrackAction("Zum Album", Icons.Album) { it.collection("album", id) }) }
        track.url?.let { url ->
            add(TrackAction("Teilen", Icons.Share) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                context.startActivity(Intent.createChooser(send, null))
            })
        }
        addAll(menu.extra)
    }

    ModalBottomSheet(onDismissRequest = nav::closeMenu, sheetState = sheet, containerColor = colors.surface) {
        Row(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(track.artworkUrl, Modifier.size(52.dp))
            Spacer(Modifier.width(14.dp))
            Column {
                Text(track.title, color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                track.artist?.let { Text(it, color = colors.textDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        HorizontalDivider(color = colors.border)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            actions.forEach { a -> ListRow(a.icon, a.label, onClick = { close { a.run(nav) } }) }
        }
    }
}

/** Radio zu einem Song: er selbst und danach ähnliche */
fun startRadio(graph: AppGraph, track: Track, title: String = "Radio: ${track.title}") {
    graph.scope.launch {
        try {
            val songs = listOf(track) + graph.youtube.radio(graph.matches.videoId(track))
            graph.player.playList(songs, from = PlayContext("radio/${track.key}", title, "Radio", track.artworkUrl))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            graph.messages.problem("Das Radio ließ sich nicht starten", e, "Nochmal") { startRadio(graph, track, title) }
        }
    }
}
