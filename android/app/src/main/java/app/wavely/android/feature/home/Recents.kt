package app.wavely.android.feature.home

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.player.PlayContext
import app.wavely.android.player.PlayerController
import app.wavely.android.player.PlayerEvent
import app.wavely.android.player.PlayerState
import kotlin.math.floor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** Zuletzt gehörte Playlist, Album, Künstler, Radio, Mix oder Stimmung – mit Warteschlange und Stelle */
@Serializable
data class RecentList(
    val key: String = "",
    val title: String = "",
    val subtitle: String = "",
    val art: String? = null,
    val queue: List<Track> = emptyList(),
    val index: Int = 0,
    val position: Double = 0.0,
    val playedAt: Long = 0,
) {
    val current: Track? get() = queue.getOrNull(index)
    val context get() = PlayContext(key, title, subtitle, art)

    /** Stand der Wiedergabe übernehmen; ein Song hinter der gemerkten Liste (Autoplay) wird angehängt */
    fun at(track: Track, position: Double, now: Long): RecentList {
        val i = queue.indexOfFirst { it.sameAs(track) }
        val list = if (i >= 0) queue else (queue + track).takeLast(MAX_QUEUE)
        return copy(queue = list, index = if (i >= 0) i else list.lastIndex, position = floor(position), playedAt = now)
    }

    companion object {
        const val MAX_QUEUE = 200

        fun of(from: PlayContext, tracks: List<Track>, index: Int, position: Double, now: Long): RecentList {
            val start = (index - 20).coerceAtLeast(0)
            val queue = tracks.drop(start).take(150)
            return RecentList(from.key, from.title, from.subtitle, from.art ?: tracks[index].artworkUrl, queue, index - start, floor(position), now)
        }
    }
}

/** „Weiterhören“ (`recent.json` wie am PC): folgt der Wiedergabe und merkt sich die letzten Listen */
class Recents(private val files: JsonFiles, private val scope: CoroutineScope, private val player: PlayerController) {
    private val _lists = MutableStateFlow(files.read<List<RecentList>>(FILE).orEmpty().filter { it.current != null })
    val lists: StateFlow<List<RecentList>> = _lists.asStateFlow()

    /** Zuletzt eingetragener Start */
    private var entered: PlayContext? = null
    private var followed = 0
    private var savedAt = 0L
    private val lock = Mutex()

    fun start() {
        // Nach dem Start: Gehört die wiederhergestellte Warteschlange zur zuletzt gehörten Liste?
        _lists.value.firstOrNull()?.let { last ->
            val state = player.state.value
            if (state.from == null && state.track?.let { last.current?.sameAs(it) } == true) {
                entered = last.context
                player.restoreContext(entered!!)
            }
        }
        scope.launch {
            // Neue Liste, Songwechsel, Pause: sofort merken
            player.state.distinctUntilChanged { a, b -> a.from === b.from && a.playing == b.playing && a.track?.key == b.track?.key && a.followed == b.followed }.collect(::update)
        }
        scope.launch {
            player.events.filterIsInstance<PlayerEvent.Progress>().collect {
                if (System.currentTimeMillis() - savedAt >= SAVE_MS) update(player.state.value)
            }
        }
    }

    private fun update(state: PlayerState) {
        val from = state.from ?: return
        val track = state.track ?: return
        val now = System.currentTimeMillis()
        val position = player.position.value
        val list = _lists.value
        val next = if (from !== entered) {
            entered = from
            followed = state.followed
            listOf(RecentList.of(from, state.queue.tracks, state.queue.index, position, now)) + list.filter { it.key != from.key }
        } else {
            val old = list.firstOrNull { it.key == from.key } ?: return
            // Neue Songs in der Playlist gehören auch hierher
            val grown = if (state.followed != followed) RecentList.of(from, state.queue.tracks, state.queue.index, position, now) else old
            followed = state.followed
            val new = grown.at(track, position, now)
            if (new.copy(playedAt = old.playedAt) == old) return
            list.map { if (it === old) new else it }
        }
        _lists.value = next.take(MAX)
        savedAt = now
        scope.launch(Dispatchers.IO) { lock.withLock { files.write(FILE, _lists.value) } }
    }

    /** Dort weiterhören, wo die Liste aufgehört hat */
    fun resume(list: RecentList) {
        val state = player.state.value
        val track = list.current ?: return
        if (state.from?.key == list.key && state.track?.sameAs(track) == true) return player.play()
        val queue = state.queue.copy(tracks = list.queue, original = list.queue, index = list.index, autoFrom = null)
        player.playQueue(queue, list.position, from = list.context)
    }

    private companion object {
        const val FILE = "recent.json"
        const val MAX = 10
        const val SAVE_MS = 30_000L
    }
}
