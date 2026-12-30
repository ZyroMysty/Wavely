package app.wavely.android.feature.together

import app.wavely.android.core.model.Track
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerCommand
import app.wavely.android.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch

/**
 * Player ohne Ton: läuft in echter Zeit, braucht zum Laden und Springen so lange wie eingestellt und
 * verhält sich an Songenden wie ExoPlayer ([follow] = am Ende stehen bleiben).
 */
class SimPlayer(scope: CoroutineScope, var loadMs: Long, var jumpMs: Long = 40, var seekMs: Long = 60) : RoomPlayer {
    override var queue = PlayQueue()
    override var speed: Float? = null
    override var onCommand: ((PlayerCommand) -> Boolean)? = null
    override val starts = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    override var failed = false

    /** Songs, die hier nicht gehen */
    val broken = mutableSetOf<String>()
    var following = false
    var mirrored = false
    var playing = false
        private set
    var suppressed = false
    var position = 0.0
    var rateChanges = 0
    var seeks = 0
    private var ready = false
    private var waitUntil = 0L
    private var pendingStart = false
    private var mirrorState = false to false

    init {
        scope.launch {
            var last = System.nanoTime()
            while (true) {
                delay(5)
                val time = System.nanoTime()
                step((time - last) / 1e9)
                last = time
            }
        }
    }

    private val loading get() = ms() < waitUntil
    val sounding get() = !mirrored && playing && ready && !loading && !suppressed && !failed
    val current: Track? get() = queue.current
    override val duration get() = current?.duration ?: 0.0
    override val live
        get() = if (mirrored) PlayerController.Live(0.0, false, false, false, false)
        else PlayerController.Live(position, playing && ready, playing && loading, ready, suppressed)

    private fun ms() = System.nanoTime() / 1_000_000

    private fun step(seconds: Double) {
        if (ready && !loading && current?.id in broken) {
            failed = true
            playing = false
        }
        if (!sounding) return
        if (pendingStart) {
            pendingStart = false
            starts.tryEmit(Unit)
        }
        position += seconds * (speed ?: 1f)
        // Länge 0 = unbekannt
        if (duration == 0.0 || position < duration) return
        position = duration
        if (following || queue.nextIndex() == null) playing = false else go(queue.nextIndex()!!, 0.0, 0)
    }

    private fun go(index: Int, at: Double, wait: Long) {
        queue = queue.copy(index = index)
        position = at
        ready = true
        failed = false
        pendingStart = true
        waitUntil = ms() + wait
    }

    override fun follow(on: Boolean) {
        following = on
    }

    override fun load(queue: PlayQueue, position: Double, play: Boolean) {
        mirrored = false
        this.queue = queue
        go(queue.index, position, loadMs)
        playing = play
    }

    override fun restore(queue: PlayQueue, position: Double) {
        mirrored = false
        this.queue = queue
        this.position = position
        playing = false
        ready = false
    }

    override fun jump(index: Int, position: Double, play: Boolean) {
        go(index, position, jumpMs)
        playing = play
    }

    override fun updateQueue(queue: PlayQueue) {
        if (this.queue.current != null) check(queue.current?.id == this.queue.current?.id) { "anderer Song" }
        this.queue = queue
    }

    override fun seek(position: Double) {
        seeks++
        this.position = position
        waitUntil = maxOf(waitUntil, ms() + seekMs)
    }

    override fun showPosition(position: Double) = Unit

    override fun setPlaying(on: Boolean) {
        if (on && !ready) go(queue.index, position, loadMs)
        // Wie ExoPlayer: Play am Songende schaltet weiter
        if (on && position >= duration && !playing) queue.nextIndex()?.let { go(it, 0.0, 0) }
        playing = on
    }

    override fun next() {
        queue.nextIndex()?.let { go(it, 0.0, jumpMs) }
        playing = true
    }

    override fun mirror(queue: PlayQueue, playing: Boolean, loading: Boolean, position: Double) {
        mirrored = true
        this.playing = false
        this.queue = queue
        this.position = position
        mirrorState = playing to loading
    }

    /** Kopfhörer abgezogen oder andere App spielt */
    fun systemPause() {
        playing = false
    }

    val shownPlaying get() = if (mirrored) mirrorState.first else playing

    /** Bedienung wie in der App: erst der Raum, sonst selbst */
    fun press(c: PlayerCommand) {
        if (onCommand?.invoke(c) == true) return
        when (c) {
            PlayerCommand.Play -> setPlaying(true)
            PlayerCommand.Pause -> setPlaying(false)
            PlayerCommand.Next -> next()
            is PlayerCommand.Seek -> seek(c.seconds)
            is PlayerCommand.Jump -> jump(c.index, 0.0, true)
            is PlayerCommand.Add -> updateQueue(queue.add(c.tracks, c.next))
            else -> error("$c")
        }
    }
}
