package app.wavely.android.feature.playlists

import app.wavely.android.core.model.Track
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** Stelle zwischen zwei Nachbarn (`null` = Anfang/Ende) */
fun posBetween(prev: Double?, next: Double?): Double = when {
    prev == null && next == null -> 1.0
    next == null -> prev!! + 1
    prev == null -> next - 1
    else -> (prev + next) / 2
}

/** Reihenfolge einer gemeinsamen Playlist: nach Stelle, bei Gleichstand nach Zeit und ID */
val itemOrder: Comparator<Item> = compareBy(Item::pos).thenBy(Item::addedAt).thenBy(Item::id)

/**
 * Alle Wavely-Playlists und was davon noch in die Cloud muss (wie `Playlists` in
 * `native/src/playlists.rs`). Unveränderlich und ohne Android: jede Aktion liefert den neuen Stand,
 * gespeichert wird er vom [PlaylistStore].
 *
 * Änderungen an gemeinsamen Playlists werden als [SharedOp] vorgemerkt und einzeln hochgeladen:
 * jeder Song ist ein eigenes Dokument, die Reihenfolge eine Zahl – so geht bei gleichzeitigen
 * Änderungen nichts verloren.
 */
data class Playlists(
    val list: List<Playlist> = emptyList(),
    val deleted: Map<String, Long> = emptyMap(),
    val ops: List<SharedOp> = emptyList(),
    /** Ich (für gemeinsame Playlists: wer hinzufügt, was ich darf) */
    val me: Member = Member(),
) {
    operator fun get(id: String): Playlist? = list.firstOrNull { it.id == id }

    /** Eine Playlist austauschen */
    fun edit(id: String, change: (Playlist) -> Playlist) = copy(list = list.map { if (it.id == id) change(it) else it })

    private fun editShared(id: String, op: SharedOp?, change: (Playlist) -> Playlist) =
        edit(id, change).let { if (op != null && get(id)?.shared != null) it.copy(ops = ops + op) else it }

    /** Darf ich diese Playlist umbenennen bzw. löschen? (Gemeinsame: nur der Besitzer) */
    fun isMine(p: Playlist) = p.shared?.isOwner(me.uid) ?: true

    /** Darf ich Einträge entfernen und die Reihenfolge ändern? */
    fun canEdit(p: Playlist) = p.shared?.canEdit(me.uid) ?: true

    fun canRemove(p: Playlist, item: Item) = p.shared?.canRemove(me.uid, item) ?: true

    fun create(id: String, name: String, tracks: List<Track>, now: Long): Playlists {
        val items = tracks.distinctBy { it.key }.map { Item(newId(), now, it) }
        return copy(list = listOf(Playlist(id, name.trim().ifEmpty { "Neue Playlist" }, createdAt = now, updatedAt = now, items = items)) + list)
    }

    fun rename(id: String, name: String, now: Long): Playlists {
        val p = get(id) ?: return this
        val wanted = name.trim()
        if (wanted.isEmpty() || wanted == p.name || !isMine(p)) return this
        return editShared(id, SharedOp.Rename(id, wanted)) { it.copy(name = wanted, updatedAt = it.touched(now)) }
    }

    /** Eigene Playlist löschen; in der Cloud bleibt eine Markierung für die anderen Geräte */
    fun delete(id: String, now: Long): Playlists {
        val p = get(id) ?: return this
        return copy(list = list - p, deleted = deleted + (id to p.touched(now)))
    }

    /** Songs einfügen (ohne [at] am Ende); was schon drin ist, wird übersprungen */
    fun add(id: String, tracks: List<Track>, now: Long, at: Int = Int.MAX_VALUE): Playlists {
        val p = get(id) ?: return this
        val known = p.items.mapTo(HashSet()) { it.track.key }
        val fresh = tracks.filter { known.add(it.key) }
        if (fresh.isEmpty()) return this
        val start = at.coerceIn(0, p.items.size)
        val next = p.items.getOrNull(start)?.pos
        var prev = p.items.getOrNull(start - 1)?.pos
        val new = fresh.map { track ->
            if (p.shared == null) return@map Item(newId(), now, track)
            val pos = posBetween(prev, next).also { prev = it }
            Item(newId(), now, track, me.uid, me.name, pos)
        }
        val items = p.items.take(start) + new + p.items.drop(start)
        return edit(id) { it.copy(items = items, updatedAt = it.touched(now)) }
            .let { if (p.shared != null) it.copy(ops = ops + new.map { item -> SharedOp.Add(id, item) }) else it }
    }

    /** Eintrag direkt hinter [after] stellen (`null` = ganz nach oben) */
    fun move(id: String, item: String, after: String?, now: Long): Playlists {
        val p = get(id) ?: return this
        val moved = p.items.firstOrNull { it.id == item } ?: return this
        if (!canEdit(p) || item == after) return this
        val rest = p.items - moved
        val to = if (after == null) 0 else rest.indexOfFirst { it.id == after } + 1
        if (after != null && to == 0) return this
        val items = rest.take(to) + moved + rest.drop(to)
        if (items == p.items) return this
        if (p.shared == null) return edit(id) { it.copy(items = items, updatedAt = it.touched(now)) }

        val prev = items.getOrNull(to - 1)?.pos
        val next = items.getOrNull(to + 1)?.pos
        val pos = posBetween(prev, next)
        // Kein Platz mehr zwischen den Nachbarn (gleiche Zahlen): alle neu durchzählen
        val full = (prev != null && pos <= prev) || (next != null && pos >= next)
        val placed = items.mapIndexed { i, x -> if (full) x.copy(pos = i + 1.0) else if (i == to) x.copy(pos = pos) else x }
        val changed = placed.zip(items).filter { (a, b) -> a.pos != b.pos }.map { (a, _) -> SharedOp.Pos(id, a.id, a.pos) }
        return edit(id) { it.copy(items = placed, updatedAt = it.touched(now)) }.copy(ops = ops + changed)
    }

    /** Eintrag entfernen; unverändert, wenn ich das bei einer gemeinsamen Playlist nicht darf */
    fun remove(id: String, item: String, now: Long): Playlists {
        val p = get(id) ?: return this
        val gone = p.items.firstOrNull { it.id == item } ?: return this
        if (!canRemove(p, gone)) return this
        return editShared(id, SharedOp.Remove(id, item)) { it.copy(items = it.items - gone, updatedAt = it.touched(now)) }
    }

    /** Songs einer gemeinsamen Playlist aus der Cloud übernehmen */
    fun setSharedItems(id: String, items: List<Item>, rev: Long, now: Long): Playlists = edit(id) { p ->
        val sorted = items.sortedWith(itemOrder)
        p.copy(items = sorted, shared = p.shared?.copy(rev = rev), updatedAt = if (sorted == p.items) p.updatedAt else p.touched(now))
    }

    /**
     * Stand der Cloud übernehmen (Playlist, gelöscht?): Die neueste Änderung gewinnt. Hier gelöschte
     * bleiben gelöscht, außer sie wurden danach auf einem anderen Gerät geändert.
     */
    fun applyRemote(remote: List<Pair<Playlist, Boolean>>): Playlists {
        val own = list.associateByTo(LinkedHashMap()) { it.id }
        val gone = deleted.toMutableMap()
        for ((r, removed) in remote) {
            val mine = own[r.id]
            // Gemeinsame Playlists haben ihren eigenen Abgleich (hier liegt höchstens ein alter Stand)
            if (mine?.shared != null || r.shared != null) continue
            val at = gone[r.id]
            when {
                at != null && !removed && r.updatedAt > at -> {
                    gone -= r.id
                    own[r.id] = r
                }
                at != null -> if (removed) gone -= r.id
                removed -> if (mine != null && mine.updatedAt <= r.updatedAt) own -= r.id
                mine == null || mine.updatedAt < r.updatedAt -> own[r.id] = r
            }
        }
        val next = own.values.toList()
        return if (next == list && gone == deleted) this else copy(list = next.sortedByDescending { it.createdAt }, deleted = gone)
    }

    /** Angemeldet als [who]; abgemeldet (`null`): gemeinsame Playlists liegen in der Cloud und verschwinden hier */
    fun signedIn(who: Member?): Playlists =
        if (who != null) copy(me = who) else copy(list = list.filter { it.shared == null }, ops = emptyList(), me = Member())
}

/** Zeitpunkt einer Änderung: nie älter als die letzte, auch wenn die Uhr eines Geräts falsch geht */
fun Playlist.touched(now: Long) = maxOf(now, updatedAt + 1)
