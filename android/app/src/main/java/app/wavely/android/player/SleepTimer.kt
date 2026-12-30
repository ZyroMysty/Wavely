package app.wavely.android.player

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Schlaf-Timer wie am PC (`native/src/keys.rs`): nach Minuten mit leisem Ausblenden oder am Ende des Songs */
class SleepTimer(
    private val scope: CoroutineScope,
    private val pause: () -> Unit,
    /** 0 bis 1 */
    private val volume: (Float) -> Unit,
    /** Am Ende des laufenden Songs anhalten */
    private val stopAtEnd: (Boolean) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    sealed interface State {
        data object Off : State
        data class Minutes(val left: Int) : State
        data object EndOfSong : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null

    fun off() {
        job?.cancel()
        job = null
        volume(1f)
        stopAtEnd(false)
        _state.value = State.Off
    }

    fun endOfSong() {
        off()
        stopAtEnd(true)
        _state.value = State.EndOfSong
    }

    fun minutes(minutes: Int) {
        off()
        val end = clock() + minutes * 60_000L
        _state.value = State.Minutes(minutes)
        job = scope.launch {
            while (true) {
                val left = end - clock()
                if (left <= FADE_MS) break
                _state.value = State.Minutes(((left + 59_999) / 60_000).toInt())
                delay(minOf(left - FADE_MS, (left - 1) % 60_000 + 1))
            }
            while (true) {
                val left = end - clock()
                if (left <= 0) break
                volume(left / FADE_MS.toFloat())
                delay(100)
            }
            pause()
            // Erst wenn wirklich Ruhe ist, wieder normale Lautstärke
            delay(300)
            off()
        }
    }

    /** Der Player hat am Ende des Songs angehalten */
    fun songEnded() {
        if (_state.value == State.EndOfSong) off()
    }

    companion object {
        val CHOICES = listOf(5, 10, 15, 30, 45, 60, 90, 120)
        const val FADE_MS = 8000L
    }
}
