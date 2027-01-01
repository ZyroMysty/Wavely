package app.wavely.android.feature.playlists

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.colors

/**
 * Zeilen am Griff umordnen. Beim Ziehen gilt die Reihenfolge in [order] (Schlüssel der Zeilen),
 * übernommen wird erst beim Loslassen über [onMove] (Zeile, neue Vorgängerin).
 */
@Stable
class Reorder(private val rows: LazyListState, keys: List<String>, private val onMove: (key: String, after: String?) -> Unit) {
    var order by mutableStateOf(keys)
        private set
    var dragged by mutableStateOf<String?>(null)
        private set
    private var shift by mutableFloatStateOf(0f)

    fun start(key: String) {
        dragged = key
        shift = 0f
    }

    fun drag(by: Float) {
        val key = dragged ?: return
        shift += by
        val visible = rows.layoutInfo.visibleItemsInfo
        val self = visible.firstOrNull { it.key == key } ?: return
        val middle = (self.offset + shift + self.size / 2).toInt()
        val over = visible.firstOrNull { it.key != key && middle in it.offset until it.offset + it.size } ?: return
        val from = order.indexOf(key)
        val to = order.indexOf(over.key)
        if (from < 0 || to < 0) return
        shift += self.offset - (if (to > from) over.offset + over.size - self.size else over.offset)
        order = order.toMutableList().apply { add(to, removeAt(from)) }
    }

    fun drop() {
        val key = dragged ?: return
        dragged = null
        shift = 0f
        onMove(key, order.getOrNull(order.indexOf(key) - 1))
    }

    /** Am Rand weiterscrollen, solange der Finger dort bleibt */
    @Composable
    fun EdgeScroll() = LaunchedEffect(dragged) {
        val key = dragged ?: return@LaunchedEffect
        while (true) {
            withFrameNanos { }
            val info = rows.layoutInfo
            val self = info.visibleItemsInfo.firstOrNull { it.key == key } ?: continue
            val speed = when {
                self.offset + shift < info.viewportStartOffset + EDGE -> -SPEED
                self.offset + shift + self.size > info.viewportEndOffset - EDGE -> SPEED
                else -> continue
            }
            drag(rows.scrollBy(speed))
        }
    }

    fun modifier(scope: LazyItemScope, key: String, movable: Boolean): Modifier = with(scope) {
        val mine = dragged == key
        Modifier.zIndex(if (mine) 1f else 0f)
            .graphicsLayer {
                translationY = if (mine) shift else 0f
                alpha = if (mine) 0.9f else 1f
            }
            .then(if (mine) Modifier else Modifier.animateItem())
            .then(if (movable) Modifier.semantics { customActions = actions(key) } else Modifier)
    }

    /** Umordnen ohne Ziehen (TalkBack) */
    private fun actions(key: String): List<CustomAccessibilityAction> {
        val at = order.indexOf(key)
        fun move(label: String, after: String?) = CustomAccessibilityAction(label) { onMove(key, after); true }
        return listOfNotNull(
            if (at > 0) move("Nach oben", order.getOrNull(at - 2)) else null,
            if (at < order.lastIndex) move("Nach unten", order[at + 1]) else null,
        )
    }

    @Composable
    fun Handle(key: String) = Box(
        Modifier.size(44.dp).pointerInput(this, key) {
            detectDragGestures(onDragStart = { start(key) }, onDragEnd = ::drop, onDragCancel = ::drop) { change, amount ->
                change.consume()
                drag(amount.y)
            }
        },
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Drag, null, tint = colors.textDim) }

    private companion object {
        const val EDGE = 48
        const val SPEED = 14f
    }
}
