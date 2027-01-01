package app.wavely.android.player

import app.wavely.android.core.model.Track
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

@Serializable
enum class Repeat {
    @SerialName("off") OFF,
    @SerialName("all") ALL,
    @SerialName("one") ONE;

    val next get() = entries[(ordinal + 1) % entries.size]
}

/** Neuer Song in einer Playlist; [prev] = Song davor, [last] = ganz hinten angehängt */
class PlaylistAdd(val track: Track, val prev: Track?, val last: Boolean)

/**
 * Warteschlange ohne Android-Abhängigkeit (wie `State` in `native/src/player.rs`). Unveränderlich:
 * jede Aktion liefert den neuen Stand, der [PlayerController] überträgt ihn an ExoPlayer.
 */
data class PlayQueue(
    val tracks: List<Track> = emptyList(),
    /** -1 = nichts ausgewählt */
    val index: Int = -1,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.OFF,
    /** Reihenfolge ohne Zufall */
    val original: List<Track> = emptyList(),
    /** Ab hier stehen Autoplay-Vorschläge */
    val autoFrom: Int? = null,
) {
    val current: Track? get() = tracks.getOrNull(index)

    /** Nächster und übernächster Song beim Weiterschalten */
    fun upcoming(): List<Track> {
        if (index < 0) return emptyList()
        return listOf(1, 2).mapNotNull { n ->
            tracks.getOrNull(index + n) ?: if (repeat == Repeat.ALL && tracks.size > n) tracks[(index + n) % tracks.size] else null
        }
    }

    /** Ziel von „Weiter“ (`null` = Ende der Warteschlange) */
    fun nextIndex(): Int? = when {
        index in 0 until tracks.lastIndex -> index + 1
        repeat == Repeat.ALL && tracks.isNotEmpty() -> 0
        else -> null
    }

    /** Neue Liste abspielen; bei Zufall läuft der angetippte Song zuerst. [order] mischt den Rest. */
    fun start(list: List<Track>, at: Int, order: (List<Track>, Track) -> List<Track>): PlayQueue {
        if (at !in list.indices) return this
        val base = copy(original = list, autoFrom = null)
        if (!shuffle) return base.copy(tracks = list, index = at)
        val first = list[at]
        return base.copy(tracks = listOf(first) + order(list.filterIndexed { i, _ -> i != at }, first), index = 0)
    }

    fun toggleShuffle(order: (List<Track>, Track) -> List<Track>): PlayQueue {
        val on = !shuffle
        val now = current ?: return copy(shuffle = on)
        if (on) {
            val rest = tracks.filterIndexed { i, _ -> i != index }
            return copy(shuffle = true, original = original.ifEmpty { tracks }, tracks = listOf(now) + order(rest, now), index = 0, autoFrom = null)
        }
        // Während des Zufalls Hinzugefügtes nicht verlieren
        val left = original.toMutableList()
        val added = tracks.filter { t ->
            val i = left.indexOfFirst { it.sameAs(t) }
            if (i >= 0) left.removeAt(i)
            i < 0
        }
        val list = original + added
        return copy(shuffle = false, tracks = list, index = list.indexOfFirst { it.sameAs(now) }.coerceAtLeast(0))
    }

    /** Direkt nach dem laufenden Song ([next]) oder ans Ende (aber vor die Autoplay-Vorschläge) */
    fun add(list: List<Track>, next: Boolean): PlayQueue {
        if (list.isEmpty()) return this
        if (index < 0) return copy(tracks = list, original = list, index = 0)
        val at = if (next) index + 1 else (autoFrom?.coerceAtLeast(index + 1) ?: tracks.size)
        val auto = autoFrom?.let { if (it >= at) it + list.size else it }
        val queue = tracks.toMutableList().apply { addAll(at, list) }
        val base = if (shuffle) {
            val after = original.indexOfFirst { it.sameAs(tracks[index]) } + 1
            original.toMutableList().apply { if (next && after > 0) addAll(after, list) else addAll(list) }
        } else {
            queue
        }
        return copy(tracks = queue, original = base, autoFrom = auto)
    }

    /**
     * In die Playlist, aus der gerade gespielt wird, kam [new] dazu: auch hier einreihen, hinter seinen
     * Vorgänger bzw. ans Ende vor die Autoplay-Vorschläge. Bei Zufall an eine Stelle, die noch kommt
     * ([pick] wählt aus 0 bis unter n). Ist er schon drin, bleibt alles, wie es ist.
     */
    fun follow(new: PlaylistAdd, pick: (Int) -> Int): PlayQueue {
        val now = current ?: return this
        val own = (autoFrom ?: tracks.size).coerceAtMost(tracks.size)
        val known = tracks.take(own) + if (shuffle) original else emptyList()
        if (now.sameAs(new.track) || known.any { it.sameAs(new.track) }) return this
        val after = maxOf(own, index + 1)
        // Kommt er sowieso noch als Vorschlag: nicht doppelt
        val list = tracks.filterIndexedTo(ArrayList()) { i, t -> i < after || !t.sameAs(new.track) }
        fun behind(songs: List<Track>) = new.prev?.takeIf { !new.last }?.let { p -> songs.indexOfFirst { it.sameAs(p) } }?.takeIf { it >= 0 }?.plus(1)
        val at = if (shuffle) index + 1 + pick(after - index) else behind(list.subList(0, own)) ?: after
        list.add(at, new.track)
        val base = if (shuffle) original.toMutableList().apply { add(behind(this) ?: size, new.track) } else list
        return copy(tracks = list, index = if (at <= index) index + 1 else index, original = base, autoFrom = autoFrom?.let { if (at <= it) it + 1 else it })
    }

    /** Autoplay: passende Songs hinten anhängen, die noch nicht in der Warteschlange stehen */
    fun extend(list: List<Track>): PlayQueue {
        val known = tracks.mapTo(HashSet()) { it.id }
        val fresh = list.filter { known.add(it.id) }.take(20)
        if (fresh.isEmpty()) return this
        return copy(tracks = tracks + fresh, original = if (shuffle) original else tracks + fresh, autoFrom = autoFrom ?: tracks.size)
    }

    /** Umsortieren; der laufende Song spielt weiter */
    fun move(from: Int, to: Int): PlayQueue {
        if (from !in tracks.indices || to !in tracks.indices || from == to) return this
        val list = tracks.toMutableList().apply { add(to, removeAt(from)) }
        val at = when {
            index == from -> to
            from < index && to >= index -> index - 1
            from > index && to <= index -> index + 1
            else -> index
        }
        // Ohne Zufall ist das die neue „richtige“ Reihenfolge
        return copy(tracks = list, index = at, original = if (shuffle) original else list)
    }

    /** Entfernen; der laufende Song bleibt */
    fun remove(at: Int): PlayQueue {
        if (at !in tracks.indices || at == index) return this
        val gone = tracks[at]
        val list = tracks.toMutableList().apply { removeAt(at) }
        val base = if (shuffle) {
            original.toMutableList().apply { indexOfFirst { it.sameAs(gone) }.takeIf { it >= 0 }?.let(::removeAt) }
        } else {
            list
        }
        return copy(tracks = list, index = if (at < index) index - 1 else index, original = base, autoFrom = autoFrom?.let { if (at < it) it - 1 else it })
    }

    /** „Leeren“: nur der laufende Song bleibt */
    fun clear(): PlayQueue {
        val left = listOfNotNull(current)
        return copy(tracks = left, original = left, index = if (left.isEmpty()) -1 else 0, autoFrom = null)
    }
}

/** Gespeicherter Stand (`resume.json`, gleiches Format wie am PC) */
@Serializable
data class Resume(
    val queue: List<Track> = emptyList(),
    val index: Int = 0,
    /** Sekunden */
    val position: Double = 0.0,
    val shuffle: Boolean = false,
    val repeat: Repeat = Repeat.OFF,
) {
    fun toQueue(): PlayQueue {
        if (queue.isEmpty()) return PlayQueue()
        return PlayQueue(queue, index.coerceIn(queue.indices), shuffle, repeat, original = queue)
    }

    companion object {
        /** Höchstens 300 Songs rund um den laufenden */
        fun of(q: PlayQueue, position: Double): Resume {
            val at = q.index.coerceAtLeast(0)
            val start = (at - 50).coerceAtLeast(0)
            return Resume(q.tracks.drop(start).take(300), at - start, kotlin.math.floor(position), q.shuffle, q.repeat)
        }
    }
}

/**
 * Song ging nicht: Soll der nächste kommen? Nach drei Fehlern hintereinander wird angehalten, statt
 * die ganze Warteschlange durchzuprobieren.
 */
class ErrorStreak {
    private var count = 0

    enum class Next { SKIP, STAY, GIVE_UP }

    fun reset() {
        count = 0
    }

    fun failed(maySkip: Boolean, hasNext: Boolean): Next {
        if (++count >= 3) {
            count = 0
            return Next.GIVE_UP
        }
        return if (maySkip && hasNext) Next.SKIP else Next.STAY
    }
}
