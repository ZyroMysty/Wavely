package app.wavely.android.feature.recap

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.Play
import app.wavely.android.core.store.PlayLog
import app.wavely.android.player.PlayerEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/**
 * Schreibt jeden gehörten Song in die Hörstatistik. Android beendet Apps im Hintergrund ohne
 * Vorwarnung, deshalb wird der laufende Song regelmäßig zwischengespeichert und beim nächsten
 * Start nachgetragen.
 */
class PlayRecorder(private val files: JsonFiles, private val log: PlayLog, private val scope: CoroutineScope, io: CoroutineDispatcher) {
    @Serializable
    private data class Running(val track: Track = Track(), val startedAt: Long = 0, val listened: Double = 0.0)

    private var running: Running? = null
    private var saved = 0.0

    /** Nacheinander, in der Reihenfolge der Ereignisse */
    private val writer = io.limitedParallelism(1)

    /** Der laufende Song, soweit er schon zählt */
    val current: Play? get() = running?.let { Play.of(it.track, it.startedAt, it.listened) }

    /** Beim Start: was beim letzten Mal nicht mehr abgeschlossen wurde */
    fun recover() = write {
        val last = files.read<Running>(FILE) ?: return@write
        Play.of(last.track, last.startedAt, last.listened)?.let(log::add)
        files.delete(FILE)
    }

    fun handle(event: PlayerEvent) {
        when (event) {
            is PlayerEvent.Started -> {
                running = Running(event.track, event.startedAt)
                saved = 0.0
            }
            is PlayerEvent.Progress -> {
                val now = Running(event.track, event.startedAt, event.listened)
                running = now
                if (now.listened - saved < SAVE_EVERY) return
                saved = now.listened
                write { files.write(FILE, now) }
            }
            is PlayerEvent.Finished -> {
                running = null
                val play = Play.of(event.track, event.startedAt, event.listened)
                write {
                    play?.let(log::add)
                    files.delete(FILE)
                }
            }
        }
    }

    private fun write(block: () -> Unit) {
        scope.launch(writer) { block() }
    }

    private companion object {
        const val FILE = "stats/playing.json"
        const val SAVE_EVERY = 10.0
    }
}
