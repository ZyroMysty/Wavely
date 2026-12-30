package app.wavely.android.core.store

import app.wavely.android.core.model.Track
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data class HistoryEntry(val track: Track, /** Unix-Millisekunden */ val playedAt: Long)

/** Zuletzt gehört auf diesem Gerät (`history.json`, neueste zuerst, wie am PC) */
class History(private val files: JsonFiles, private val scope: CoroutineScope, private val io: CoroutineDispatcher) {
    private val _entries = MutableStateFlow(files.read<List<HistoryEntry>>(FILE).orEmpty())
    val entries: StateFlow<List<HistoryEntry>> = _entries.asStateFlow()

    fun add(track: Track, now: Long = System.currentTimeMillis()) {
        // Derselbe Song direkt nochmal innerhalb einer Minute: nicht doppelt eintragen
        val first = _entries.value.firstOrNull()
        if (first != null && first.track.sameAs(track) && now - first.playedAt < 60_000) return
        _entries.update { (listOf(HistoryEntry(track, now)) + it).take(MAX) }
        scope.launch(io) { files.write(FILE, _entries.value) }
    }

    /** Auf anderen Geräten Gehörtes einsortieren */
    fun merge(other: List<HistoryEntry>) {
        if (other.isEmpty()) return
        _entries.update { mine ->
            (mine + other).distinctBy { it.playedAt to it.track.id }.sortedByDescending { it.playedAt }.take(MAX)
        }
        scope.launch(io) { files.write(FILE, _entries.value) }
    }

    companion object {
        private const val FILE = "history.json"
        const val MAX = 300
    }
}
