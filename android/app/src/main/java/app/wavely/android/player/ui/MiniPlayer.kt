package app.wavely.android.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Cover
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.colors

/** Leiste über der Navigation; antippen oder hochziehen öffnet die große Ansicht */
@Composable
fun MiniPlayer(graph: AppGraph, onOpen: () -> Unit) {
    val state by graph.player.state.collectAsStateWithLifecycle()
    val position = graph.player.position.collectAsStateWithLifecycle()
    val track = state.track ?: return
    val c = colors
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).clip(RoundedCornerShape(12.dp)).background(c.surface2)
            .pointerInput(Unit) {
                var dragged = 0f
                detectVerticalDragGestures(onDragStart = { dragged = 0f }) { _, by ->
                    dragged += by
                    if (dragged < -24.dp.toPx()) {
                        dragged = 0f
                        onOpen()
                    }
                }
            }
            .clickable(onClickLabel = "Player öffnen", onClick = onOpen),
    ) {
        Row(Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(track.artworkUrl, Modifier.size(42.dp), px = 160)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(track.title, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(state.error ?: track.artist.orEmpty(), color = if (state.error != null) c.accent else c.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            PlayButton(state.playing, state.loading, plain = true) { graph.player.toggle() }
            IconButton({ graph.player.next() }) { Icon(Icons.Next, "Weiter", tint = c.text) }
        }
        Box(
            Modifier.fillMaxWidth().height(2.dp).background(c.border).drawBehind {
                val part = if (state.duration > 0) (position.value / state.duration).coerceIn(0.0, 1.0).toFloat() else 0f
                drawRect(c.accent, size = Size(size.width * part, size.height))
            },
        )
    }
}

@Composable
internal fun PlayButton(playing: Boolean, loading: Boolean, plain: Boolean, onClick: () -> Unit) {
    val c = colors
    val label = if (playing) "Pause" else "Abspielen"
    if (plain) {
        IconButton(onClick) {
            if (loading) CircularProgressIndicator(Modifier.size(22.dp), color = c.accent, strokeWidth = 2.dp)
            else Icon(if (playing) Icons.Pause else Icons.Play, label, Modifier.size(28.dp), tint = c.text)
        }
        return
    }
    Box(Modifier.size(68.dp).clip(RoundedCornerShape(50)).background(c.accent).clickable(onClickLabel = label, onClick = onClick), contentAlignment = Alignment.Center) {
        if (loading) CircularProgressIndicator(Modifier.size(30.dp), color = c.onAccent, strokeWidth = 3.dp)
        else Icon(if (playing) Icons.Pause else Icons.Play, label, Modifier.size(36.dp), tint = c.onAccent)
    }
}
