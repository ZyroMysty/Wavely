package app.wavely.android.feature.together

import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerCommand
import app.wavely.android.player.PlayerController
import app.wavely.android.player.PlayerEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map

/** Was der Raum vom Player braucht. Alle Befehle wirken sofort hier und gehen nicht noch einmal an den Raum. */
interface RoomPlayer {
    val queue: PlayQueue

    /** Länge des laufenden Songs (s), 0 = unbekannt */
    val duration: Double
    val live: PlayerController.Live

    /** Der Song ging nicht; „Nochmal“ versucht es erneut */
    val failed: Boolean

    /** Ein neuer Song ist gerade zu hören */
    val starts: Flow<Unit>

    /** Bedienung abfangen; `null` = alles wieder selbst */
    var onCommand: ((PlayerCommand) -> Boolean)?

    /** Tempo im Raum, `null` = wieder wie in den Einstellungen */
    var speed: Float?

    /** Mitglied: nie selbst weiterschalten – nicht am Ende, nicht bei Fehlern, kein Autoplay */
    fun follow(on: Boolean)

    /** Neu laden; auch pausiert schon vorausladen */
    fun load(queue: PlayQueue, position: Double, play: Boolean)

    /** Warteschlange pausiert zurückholen, geladen wird erst beim Abspielen */
    fun restore(queue: PlayQueue, position: Double)

    /** Anderer Song derselben Warteschlange (ist oft schon vorgeladen) */
    fun jump(index: Int, position: Double, play: Boolean)

    /** Neue Warteschlange um den laufenden Song herum */
    fun updateQueue(queue: PlayQueue)
    fun seek(position: Double)

    /** Nur die Anzeige */
    fun showPosition(position: Double)
    fun setPlaying(on: Boolean)
    fun next()

    /** Nur anzeigen, kein Ton */
    fun mirror(queue: PlayQueue, playing: Boolean, loading: Boolean, position: Double)
}

class ControllerPlayer(private val player: PlayerController) : RoomPlayer {
    private val state get() = player.state.value
    override val queue get() = state.queue
    override val duration get() = state.duration
    override val live get() = player.live
    override val failed get() = state.error != null
    override val starts = player.events.filterIsInstance<PlayerEvent.Started>().map { }
    override var onCommand by player::interceptor
    override var speed by player::speedOverride

    override fun follow(on: Boolean) {
        player.followsOther = on
        player.stopAfterEachTrack(on)
    }

    override fun load(queue: PlayQueue, position: Double, play: Boolean) {
        player.playQueue(queue, position)
        if (!play) setPlaying(false)
    }

    override fun restore(queue: PlayQueue, position: Double) = player.playQueue(queue, position, play = false)

    override fun jump(index: Int, position: Double, play: Boolean) = player.direct {
        jump(index)
        if (position > 0) seek(position)
        if (!play) pause()
    }

    override fun updateQueue(queue: PlayQueue) = player.updateQueue(queue)
    override fun seek(position: Double) = player.direct { seek(position) }
    override fun showPosition(position: Double) = player.showPosition(position)
    override fun setPlaying(on: Boolean) = player.direct { if (on) play() else pause() }
    override fun next() = player.direct { next() }
    override fun mirror(queue: PlayQueue, playing: Boolean, loading: Boolean, position: Double) = player.mirror(queue, playing, loading, position)
}
