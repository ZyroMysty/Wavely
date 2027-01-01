package app.wavely.android.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import app.wavely.android.core.Cause
import app.wavely.android.core.ErrorLog
import app.wavely.android.core.Messages
import app.wavely.android.core.Problem
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.ui.coverUrl
import java.util.Collections
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Was die Oberfläche vom Player wissen muss (die Position steht getrennt in [PlayerController.position]) */
data class PlayerState(
    val queue: PlayQueue = PlayQueue(),
    /** Läuft oder soll laufen (Knopf zeigt „Pause“) */
    val playing: Boolean = false,
    val loading: Boolean = false,
    /** Sekunden */
    val duration: Double = 0.0,
    val error: String? = null,
    /** Beim Fehler: „Erneut versuchen“ zeigen */
    val errorRetry: Boolean = false,
    /** Woher die Warteschlange stammt (`null` = einzelne Songs, Suche, Verlauf) */
    val from: PlayContext? = null,
    /** So oft kamen seit dem Start Songs aus der Liste nach (siehe [PlayerController.follow]) */
    val followed: Int = 0,
) {
    val track: Track? get() = queue.current
}

/**
 * Playlist, Album, Künstler, Radio …, aus dem gerade gespielt wird – für „Weiterhören“ auf der
 * Startseite. Absichtlich ohne `equals`: Jeder Start ist ein eigener.
 */
class PlayContext(
    /** Bleibt für dieselbe Liste gleich, z. B. „album/<id>“ */
    val key: String,
    val title: String,
    /** Art der Liste: „Album“, „Playlist“, „Radio“ … */
    val subtitle: String,
    val art: String? = null,
)

/** Ereignisse für Verlauf, Punkte, Rückblick, Abgleich … */
sealed interface PlayerEvent {
    /** Der Song ist wirklich zu hören ([startedAt] in Unix-Millisekunden) */
    data class Started(val track: Track, val startedAt: Long) : PlayerEvent

    /** Etwa zweimal je Sekunde; [listened] = wirklich gehörte Sekunden (ohne Springen) */
    data class Progress(val track: Track, val startedAt: Long, val position: Double, val duration: Double, val listened: Double) : PlayerEvent

    /** Song gewechselt oder beendet */
    data class Finished(val track: Track, val startedAt: Long, val listened: Double) : PlayerEvent
}

/** Befehle, die eine Funktion abfangen kann (z. B. „Gemeinsam hören“ schickt sie an den Raum) */
sealed interface PlayerCommand {
    data object Play : PlayerCommand
    data object Pause : PlayerCommand
    data object Next : PlayerCommand
    data object Previous : PlayerCommand
    data class Seek(val seconds: Double) : PlayerCommand
    data class Jump(val index: Int) : PlayerCommand
    data class Move(val from: Int, val to: Int) : PlayerCommand
    data class Remove(val index: Int) : PlayerCommand
    data object Clear : PlayerCommand
    data class Add(val tracks: List<Track>, val next: Boolean) : PlayerCommand
    data class PlayList(val tracks: List<Track>, val index: Int) : PlayerCommand
}

/** Was der Player von außen braucht */
class PlayerSources(
    /** Datei oder Stream zu einem Song */
    val audio: suspend (Track) -> AudioSource,
    /** Adresse schon vorab holen */
    val prefetch: suspend (Track) -> Unit,
    /** Passende Songs für Autoplay */
    val radio: suspend (Track) -> List<Track>,
    /** Wissen für Smart Shuffle */
    val shuffle: () -> SmartShuffle,
)

/**
 * Steuert Warteschlange und Wiedergabe. Einzige Stelle, die ExoPlayer anfasst; die Oberfläche, die
 * Benachrichtigung und Kopfhörertasten (über [SessionPlayer]) benutzen alle diese Befehle.
 * Nur im UI-Thread aufrufen.
 */
@OptIn(UnstableApi::class)
class PlayerController(
    context: Context,
    http: okhttp3.OkHttpClient,
    private val scope: CoroutineScope,
    private val files: JsonFiles,
    private val settings: SettingsStore,
    private val messages: Messages,
    private val sources: PlayerSources,
) {
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    private val _position = MutableStateFlow(0.0)

    /** Sekunden */
    val position: StateFlow<Double> = _position.asStateFlow()

    /** Stelle genau jetzt (Sekunden); [position] ist bis zu eine halbe Sekunde alt */
    fun exactPosition(): Double = if (exo.isPlaying) exo.currentPosition / 1000.0 else _position.value

    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<PlayerEvent> = _events.asSharedFlow()

    /** Liefert `true`, wenn der Befehl anderswo ausgeführt wird. Eigene Aufrufe von dort über [direct]. */
    var interceptor: ((PlayerCommand) -> Boolean)? = null
    private var bypass = false

    /** Autoplay und Weiterspringen nach Fehlern aussetzen (Mitglied im Raum, Rückblick-Story) */
    var followsOther = false

    /** Festes Tempo statt dem aus den Einstellungen; gemeinsam hören heißt für alle gleich schnell */
    var speedOverride: Float? = null
        set(value) {
            if (field == value) return
            field = value
            applySpeed()
        }

    /** Zeigt nur den Stand eines anderen Geräts, hier läuft nichts (siehe [mirror]) */
    private var mirrored = false

    /** Gemessene Lautheit je Song (`loudness.json` wie am PC, höchstens [MAX_LOUDNESS]) */
    private val loudness = Collections.synchronizedMap(LinkedHashMap(files.read<Map<String, Float>>(LOUDNESS).orEmpty()))
    private val leveler = Leveler(loudness::get) { song, lufs ->
        loudness[song] = lufs
        val copy = synchronized(loudness) {
            while (loudness.size > MAX_LOUDNESS) loudness.remove(loudness.keys.first())
            LinkedHashMap(loudness)
        }
        scope.launch(Dispatchers.IO) { files.write<Map<String, Float>>(LOUDNESS, copy) }
    }

    val exo: ExoPlayer = ExoPlayer.Builder(context, LevelingRenderers(context, leveler))
        .setMediaSourceFactory(
            ProgressiveMediaSource.Factory(TrackDataSource.Factory(http, sources.audio) as DataSource.Factory).setLoadErrorHandlingPolicy(NoRetry),
        )
        // Audiofokus: bei Anrufen und Navigation leiser bzw. Pause
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        // Kopfhörer abgezogen: Pause statt Lautsprecher
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setMaxSeekToPreviousPositionMs(3000)
        .build()

    val sleep = SleepTimer(scope, ::pause, { exo.volume = it }, { exo.pauseAtEndOfMediaItems = it })

    private val queue get() = _state.value.queue
    private var listening: Listening? = null
    /** Der Song wurde gewechselt, war aber noch nicht zu hören */
    private var startPending = true
    private val errors = ErrorStreak()
    /** Still wiederholt wird je Song nur einmal */
    private var retried = false
    private var recovery: Job? = null
    private var autoplayFor: String? = null
    private var preparedFor: String? = null
    private var lastSave = 0L
    private val saveLock = Mutex()

    private class Listening(val track: Track, val startedAt: Long) {
        var listened = 0.0
        var last = 0.0
    }

    init {
        exo.preloadConfiguration = ExoPlayer.PreloadConfiguration(PRELOAD_US)
        exo.addListener(Listener())
        restore()
        scope.launch { settings.state.map { it.playbackRate to it.preservePitch }.distinctUntilChanged().collect { applySpeed() } }
        scope.launch { settings.state.collect { leveler.enabled = it.normalize } }
        scope.launch {
            while (true) {
                delay(TICK_MS)
                if (exo.isPlaying) tick()
            }
        }
    }

    // --- Befehle ---------------------------------------------------------------

    private fun intercepted(command: PlayerCommand) = !bypass && interceptor?.invoke(command) == true

    /** Befehle ausführen, ohne dass der [interceptor] sie sieht */
    fun direct(block: PlayerController.() -> Unit) {
        val before = bypass
        bypass = true
        try {
            block()
        } finally {
            bypass = before
        }
    }

    /** [from]: Liste für „Weiterhören“; ohne sie zählen die Songs einzeln */
    fun playList(tracks: List<Track>, index: Int = 0, from: PlayContext? = null) {
        if (tracks.isEmpty() || intercepted(PlayerCommand.PlayList(tracks, index))) return
        finishListening()
        load(queue.start(tracks, index.coerceIn(tracks.indices)) { rest, first -> order(rest, first) }, 0.0, from)
        play(direct = true)
    }

    /** Liste gemischt abspielen (schaltet den Zufall ein) */
    fun playShuffled(tracks: List<Track>, from: PlayContext? = null) {
        if (tracks.isEmpty()) return
        val first = order(tracks, null).first()
        if (!queue.shuffle) setQueue(queue.copy(shuffle = true))
        playList(tracks, tracks.indexOf(first).coerceAtLeast(0), from)
    }

    /** Fertigen Stand übernehmen, z. B. „Am PC gehört … Weiterhören“ */
    fun playQueue(next: PlayQueue, position: Double, play: Boolean = true, from: PlayContext? = null) {
        finishListening()
        load(next, position, from)
        if (play) play(direct = true)
    }

    /** Nach einem Neustart: Die wiederhergestellte Warteschlange gehört zu dieser Liste */
    fun restoreContext(from: PlayContext) = _state.update { it.copy(from = from) }

    /** In die Liste [key] kamen Songs dazu: Wird sie gerade gespielt, kommen sie auch in die Warteschlange */
    fun follow(key: String, added: List<PlaylistAdd>) {
        if (_state.value.from?.key != key || mirrored || followsOther) return
        val next = added.fold(queue) { q, a -> q.follow(a) { Random.nextInt(it) } }
        if (next == queue) return
        setQueue(next)
        _state.update { it.copy(followed = it.followed + 1) }
    }

    fun toggle() = if (_state.value.playing) pause() else play()

    fun play() = play(direct = false)

    private fun play(direct: Boolean) {
        if (queue.current == null || (!direct && intercepted(PlayerCommand.Play))) return
        when (exo.playbackState) {
            Player.STATE_IDLE -> {
                retried = false
                _state.update { it.copy(error = null, errorRetry = false) }
                exo.prepare()
            }
            Player.STATE_ENDED -> exo.seekToDefaultPosition()
        }
        exo.play()
    }

    fun pause() {
        if (!intercepted(PlayerCommand.Pause)) exo.pause()
    }

    fun next() {
        if (intercepted(PlayerCommand.Next)) return
        val target = queue.nextIndex()
        if (target == null) exo.pause() else goTo(target)
    }

    fun previous() {
        if (intercepted(PlayerCommand.Previous)) return
        if (exo.currentPosition > 3000 || queue.index <= 0) seekNow(0.0) else goTo(queue.index - 1)
    }

    fun seek(seconds: Double) {
        if (!intercepted(PlayerCommand.Seek(seconds))) seekNow(seconds)
    }

    private fun seekNow(seconds: Double) {
        exo.seekTo((seconds * 1000).toLong())
        _position.value = seconds
        saveResume()
    }

    fun jump(index: Int) {
        if (index in queue.tracks.indices && !intercepted(PlayerCommand.Jump(index))) goTo(index)
    }

    /** „Erneut versuchen“: laufenden Song an derselben Stelle neu laden */
    fun retry() {
        errors.reset()
        play(direct = true)
    }

    fun add(tracks: List<Track>, next: Boolean) {
        if (tracks.isEmpty() || intercepted(PlayerCommand.Add(tracks, next))) return
        setQueue(queue.add(tracks, next))
    }

    fun move(from: Int, to: Int) {
        if (!intercepted(PlayerCommand.Move(from, to))) setQueue(queue.move(from, to))
    }

    fun remove(index: Int) {
        if (!intercepted(PlayerCommand.Remove(index))) setQueue(queue.remove(index))
    }

    fun clearQueue() {
        if (!intercepted(PlayerCommand.Clear)) setQueue(queue.clear())
    }

    fun toggleShuffle() = setQueue(queue.toggleShuffle { rest, now -> order(rest, now) })

    fun cycleRepeat() = setRepeat(queue.repeat.next)

    fun setRepeat(repeat: Repeat) {
        exo.repeatMode = mode(repeat)
        setQueue(queue.copy(repeat = repeat))
    }

    private fun order(rest: List<Track>, first: Track?) =
        if (settings.value.smartShuffle) sources.shuffle().order(rest, first) else rest.shuffled()

    private fun applySpeed() {
        val speed = (speedOverride ?: settings.value.playbackRate).coerceIn(0.25f, 3f)
        exo.playbackParameters = PlaybackParameters(speed, if (speedOverride != null || settings.value.preservePitch) 1f else speed)
    }

    // --- Für „Zusammen hören“ -------------------------------------------------------------

    /** Genauer Stand von jetzt ([state] und [position] hinken bis zu einer halben Sekunde hinterher) */
    class Live(
        /** Sekunden */
        val position: Double,
        /** Soll laufen */
        val playing: Boolean,
        val loading: Boolean,
        /** Song ist geladen oder lädt */
        val ready: Boolean,
        /** Das System hält den Ton gerade an (Anruf) */
        val suppressed: Boolean,
    )

    val live: Live
        get() {
            val recovering = recovery?.isActive == true
            val ready = exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_BUFFERING
            return Live(
                position = exo.currentPosition / 1000.0,
                playing = exo.playWhenReady && (ready || recovering),
                loading = exo.playWhenReady && (exo.playbackState == Player.STATE_BUFFERING || recovering),
                ready = ready,
                suppressed = exo.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            )
        }

    /** Am Ende des Songs anhalten, statt selbst weiterzuschalten */
    fun stopAfterEachTrack(on: Boolean) {
        exo.pauseAtEndOfMediaItems = on
    }

    /** Andere Warteschlange um den laufenden Song herum; er selbst muss derselbe bleiben und spielt weiter */
    fun updateQueue(next: PlayQueue) {
        exo.repeatMode = mode(next.repeat)
        setQueue(next)
    }

    /** Nur den Regler schon dorthin stellen, gesprungen wird gleich (geplanter Zeitpunkt) */
    fun showPosition(seconds: Double) {
        _position.value = seconds
    }

    /** Fernbedienung: Song, Warteschlange und Stelle eines anderen Geräts zeigen. Endet mit [playQueue]. */
    fun mirror(queue: PlayQueue, playing: Boolean, loading: Boolean, position: Double) {
        if (!mirrored) {
            finishListening()
            recovery?.cancel()
            mirrored = true
            exo.stop()
            exo.clearMediaItems()
        }
        _state.value = PlayerState(queue, playing, loading, queue.current?.duration ?: 0.0)
        _position.value = position
    }

    // --- Übertragung an ExoPlayer ----------------------------------------------------

    private fun goTo(index: Int) {
        finishListening()
        recovery?.cancel()
        _state.update { it.copy(error = null, errorRetry = false) }
        exo.seekTo(index, 0)
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
        exo.play()
    }

    private fun load(next: PlayQueue, position: Double, from: PlayContext?) {
        recovery?.cancel()
        mirrored = false
        retried = false
        startPending = true
        errors.reset()
        _position.value = position
        _state.value = PlayerState(queue = next, duration = next.current?.duration ?: 0.0, from = from)
        exo.stop()
        exo.repeatMode = mode(next.repeat)
        exo.setMediaItems(next.tracks.map(::mediaItem), next.index.coerceAtLeast(0), (position * 1000).toLong())
        saveResume()
    }

    /** Warteschlange ändern, ohne den laufenden Song anzufassen */
    private fun setQueue(next: PlayQueue) {
        val old = queue
        if (next == old) return
        _state.update { it.copy(queue = next, duration = if (old.current == null) next.current?.duration ?: 0.0 else it.duration) }
        if (next.tracks != old.tracks && !mirrored) transfer(old, next)
        preparedFor = null
        saveResume()
    }

    private fun transfer(old: PlayQueue, next: PlayQueue) {
        if (old.index < 0 || next.index < 0) {
            exo.setMediaItems(next.tracks.map(::mediaItem), next.index.coerceAtLeast(0), 0)
            return
        }
        // Alles nach und vor dem laufenden Song austauschen, aber gleich gebliebene Ränder stehen lassen
        replace(old.tracks, next.tracks, old.index + 1, next.index + 1, tail = true)
        replace(old.tracks, next.tracks, old.index, next.index, tail = false)
    }

    private fun replace(old: List<Track>, next: List<Track>, oldAt: Int, nextAt: Int, tail: Boolean) {
        val offset = if (tail) oldAt else 0
        val a = if (tail) old.drop(oldAt) else old.take(oldAt)
        val b = if (tail) next.drop(nextAt) else next.take(nextAt)
        val same = a.zip(b).takeWhile { (x, y) -> x == y }.size
        val sameEnd = a.drop(same).asReversed().zip(b.drop(same).asReversed()).takeWhile { (x, y) -> x == y }.size
        if (same + sameEnd < a.size) exo.removeMediaItems(offset + same, offset + a.size - sameEnd)
        if (same + sameEnd < b.size) exo.addMediaItems(offset + same, b.subList(same, b.size - sameEnd).map(::mediaItem))
    }

    private fun mode(repeat: Repeat) = when (repeat) {
        Repeat.OFF -> Player.REPEAT_MODE_OFF
        Repeat.ALL -> Player.REPEAT_MODE_ALL
        Repeat.ONE -> Player.REPEAT_MODE_ONE
    }

    private fun mediaItem(track: Track): MediaItem = MediaItem.Builder()
        .setMediaId(track.key)
        .setUri(trackUri(track))
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .setArtworkUri(track.coverUrl(544)?.let(Uri::parse))
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .build(),
        )
        .build()

    // --- Ereignisse von ExoPlayer --------------------------------------------------------

    private inner class Listener : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
            finishListening()
            startPending = true
            retried = false
            val index = exo.currentMediaItemIndex
            _position.value = exo.currentPosition / 1000.0
            _state.update { s ->
                val q = s.queue.copy(index = index.coerceAtMost(s.queue.tracks.lastIndex))
                s.copy(queue = q, duration = q.current?.duration ?: 0.0, error = null, errorRetry = false)
            }
            sync()
            saveResume()
            if (exo.isPlaying) started()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_TIMELINE_CHANGED)) sync()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            sync()
            if (isPlaying) started() else saveResume()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            listening?.last = new.positionMs / 1000.0
            _position.value = new.positionMs / 1000.0
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) sleep.songEnded()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                sleep.songEnded()
                finishListening()
                startPending = true
                exo.pause()
            }
        }

        override fun onPlayerError(error: PlaybackException) = failed(error)
    }

    private fun sync() {
        if (mirrored) return
        val ready = exo.playbackState
        val known = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.div(1000.0)
        _state.update {
            it.copy(
                playing = exo.playWhenReady && ready != Player.STATE_ENDED && (ready != Player.STATE_IDLE || recovery?.isActive == true),
                loading = exo.playWhenReady && (ready == Player.STATE_BUFFERING || recovery?.isActive == true),
                duration = known ?: it.duration,
            )
        }
    }

    private fun started() {
        errors.reset()
        if (!startPending) return
        startPending = false
        val track = queue.current ?: return
        val now = System.currentTimeMillis()
        listening = Listening(track, now).apply { last = exo.currentPosition / 1000.0 }
        _events.tryEmit(PlayerEvent.Started(track, now))
        extendWithAutoplay(track)
    }

    private fun tick() {
        val seconds = exo.currentPosition / 1000.0
        _position.value = seconds
        listening?.let { l ->
            val delta = seconds - l.last
            if (delta > 0 && delta < 5) l.listened += delta
            l.last = seconds
            _events.tryEmit(PlayerEvent.Progress(l.track, l.startedAt, seconds, _state.value.duration, l.listened))
        }
        if (seconds >= 2) prepareNext()
        if (System.currentTimeMillis() - lastSave >= 5000) saveResume()
    }

    private fun finishListening() {
        val l = listening ?: return
        listening = null
        _events.tryEmit(PlayerEvent.Finished(l.track, l.startedAt, l.listened))
    }

    /** Adressen der nächsten zwei Songs holen; den Anfang des nächsten lädt ExoPlayer dann selbst vor */
    private fun prepareNext() {
        val q = queue
        val key = "${q.index}|${q.current?.key}"
        if (preparedFor == key) return
        preparedFor = key
        val next = q.upcoming()
        scope.launch { next.forEach { sources.prefetch(it) } }
    }

    /** Am Ende der Warteschlange passende Songs anhängen */
    private fun extendWithAutoplay(seed: Track) {
        val q = queue
        val nearEnd = q.index + 2 >= q.tracks.size
        if (!settings.value.autoplay || followsOther || !nearEnd || q.repeat != Repeat.OFF || seed.source == Track.LOCAL || autoplayFor == seed.key) return
        autoplayFor = seed.key
        scope.launch {
            val more = try {
                sources.radio(seed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Autoplay", e)
                autoplayFor = null
                return@launch
            }
            if (queue.current?.sameAs(seed) == true && queue.repeat == Repeat.OFF) setQueue(queue.extend(more))
        }
    }

    /**
     * Vorübergehende Fehler (Internet weg, YouTube blockt) einmal still wiederholen. Gesperrte und
     * gelöschte Songs überspringen, nach drei Fehlern hintereinander anhalten.
     */
    private fun failed(error: PlaybackException) {
        Log.w(TAG, "Wiedergabe von ${queue.current?.key}", error)
        val index = queue.index
        val title = queue.current?.title
        recovery?.cancel()
        recovery = scope.launch {
            val cause = Problem.diagnose(error.cause ?: error)
            if (queue.index != index || exo.playerError == null) return@launch
            if (cause.temporary && !retried) {
                retried = true
                delay(1500)
                if (queue.index == index && exo.playerError != null) exo.prepare()
                return@launch
            }
            ErrorLog.report("wiedergabe", error.errorCodeName, error)
            val broken = error.errorCode in 3000..4999 // Datei defekt oder nicht abspielbar
            val next = errors.failed(!followsOther && (cause == Cause.UNAVAILABLE || broken), index + 1 < queue.tracks.size)
            if (next == ErrorStreak.Next.SKIP) {
                messages.show("„$title“ ist nicht verfügbar – weiter mit dem nächsten Song")
                exo.seekTo(index + 1, 0)
                exo.prepare()
                return@launch
            }
            exo.pause()
            _state.update {
                if (next == ErrorStreak.Next.GIVE_UP) it.copy(error = "Mehrere Songs gingen nicht – angehalten", errorRetry = true)
                else it.copy(error = cause.short(), errorRetry = cause.retryable)
            }
        }.also { job -> job.invokeOnCompletion { scope.launch { sync() } } }
        sync()
    }

    /** Laden wiederholt [ChunkedStream] schon selbst, ExoPlayer soll nicht noch einmal warten */
    private object NoRetry : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
        override fun getMinimumLoadableRetryCount(dataType: Int) = 0
    }

    // --- Merken und Wiederherstellen ------------------------------------------------------

    fun saveResume() {
        if (mirrored) return
        lastSave = System.currentTimeMillis()
        val q = queue
        val at = _position.value
        scope.launch(Dispatchers.IO) { saveLock.withLock { files.write(RESUME, Resume.of(q, at)) } }
    }

    /** Stand vom letzten Mal: pausiert, geladen wird erst beim Abspielen */
    private fun restore() {
        val resume = files.read<Resume>(RESUME) ?: return
        val q = resume.toQueue()
        if (q.current == null) return
        _state.value = PlayerState(queue = q, duration = q.current?.duration ?: 0.0)
        _position.value = resume.position
        exo.repeatMode = mode(q.repeat)
        exo.setMediaItems(q.tracks.map(::mediaItem), q.index, (resume.position * 1000).toLong())
    }

    /** Dienst beendet: Decoder freigeben, Warteschlange und Stelle bleiben */
    fun release() {
        saveResume()
        exo.stop()
    }

    private companion object {
        const val TAG = "Wavely"
        const val RESUME = "resume.json"
        const val LOUDNESS = "loudness.json"
        const val MAX_LOUDNESS = 3000
        const val TICK_MS = 500L
        const val PRELOAD_US = 10_000_000L
    }
}
