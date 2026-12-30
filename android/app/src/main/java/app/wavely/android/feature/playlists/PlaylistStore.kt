package app.wavely.android.feature.playlists

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Hält die Playlists, speichert jede Änderung (`playlists.json` wie am PC) und meldet sie dem Abgleich */
class PlaylistStore(
    private val files: JsonFiles,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(load())
    val state: StateFlow<Playlists> = _state.asStateFlow()
    val value: Playlists get() = _state.value

    private val _edits = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Hier wurde etwas geändert, das in die Cloud gehört */
    val edits: SharedFlow<Unit> = _edits.asSharedFlow()

    private val saveLock = Any()

    private fun load(): Playlists {
        val pending = files.read<Pending>(PENDING) ?: Pending()
        val list = files.read<PlaylistFile>(FILE)?.playlists.orEmpty()
        // Beim Beenden kann nur die erste der beiden Dateien fertig geworden sein: Gelöschtes bleibt gelöscht
        return Playlists(list.filter { it.shared != null || it.id !in pending.deleted }, pending.deleted, pending.ops)
    }

    /** Stand ändern, ohne den Abgleich anzustoßen (z. B. mit Daten aus der Cloud); `false` = nichts geändert */
    @Synchronized
    fun apply(change: (Playlists) -> Playlists): Boolean {
        val before = _state.value
        val after = change(before)
        if (after == before) return false
        _state.value = after
        scope.launch(io) { save() }
        return true
    }

    /** Änderung durch die Nutzerin */
    fun edit(change: (Playlists) -> Playlists): Boolean = apply(change).also { if (it) _edits.tryEmit(Unit) }

    /** Schreibt immer den neuesten Stand; das Vorgemerkte zuerst, damit keine Löschung verloren geht */
    private fun save() = synchronized(saveLock) {
        val s = _state.value
        files.write(PENDING, Pending(s.deleted, s.ops))
        files.write(FILE, PlaylistFile(playlists = s.list))
    }

    // --- Befehle ------------------------------------------------------------------------

    fun create(name: String, tracks: List<Track>): String = newId().also { id -> edit { it.create(id, name, tracks, now()) } }

    fun rename(id: String, name: String) = edit { it.rename(id, name, now()) }

    fun delete(id: String) = edit { it.delete(id, now()) }

    /** Gibt die Zahl der neuen Songs zurück */
    fun add(id: String, tracks: List<Track>): Int {
        var added = 0
        edit { before -> before.add(id, tracks, now()).also { after -> added = (after[id]?.items?.size ?: 0) - (before[id]?.items?.size ?: 0) } }
        return added
    }

    fun move(id: String, item: String, after: String?) = edit { it.move(id, item, after, now()) }

    fun remove(id: String, item: String) = edit { it.remove(id, item, now()) }

    companion object {
        private const val FILE = "playlists.json"
        private const val PENDING = "playlists-pending.json"
    }
}
