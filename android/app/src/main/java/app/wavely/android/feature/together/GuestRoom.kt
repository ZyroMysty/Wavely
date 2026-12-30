package app.wavely.android.feature.together

import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.core.str
import app.wavely.android.feature.friends.forFriend
import app.wavely.android.feature.friends.num
import app.wavely.android.feature.friends.parseTrack
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerCommand
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Mitglied: folgt dem Gastgeber. Der eigene Player schaltet nie selbst weiter; was hier schiefgeht
 * (Song lädt nicht, Internet weg), bleibt hier. Bedienung geht als Wunsch an den Gastgeber.
 */
internal class GuestRoom private constructor(env: RoomEnv, first: Room, private val myName: String, val saved: PlayQueue, val savedPosition: Double) : ActiveRoom(env, first) {
    /** Stand des Gastgebers */
    private var host: HostState? = null
    private var hostSeen = clock.server()

    /** Sein Ausschnitt der Warteschlange */
    private var tracks: List<Track> = emptyList()
    private var keys: List<String> = emptyList()
    private var start = 0
    private var rawQueue: JsonElement? = null

    /** Welcher Song hier geladen ist bzw. lädt */
    private var loaded: String? = null
    private var loadStarted: Long? = null
    private var jumped = false

    /** Gemessene Ladezeiten (s): So weit voraus wird ein Song gestartet – neu geladen, vorgeladen, gespult */
    private var loadCost = 1.5
    private var jumpCost = 0.2
    private var seekCost = 0.1
    private var measureSeek = false

    /** So oft darf nach einem Sprung oder Songstart noch einmal genau gesprungen werden, statt lange nachzuführen */
    private var refine = 0

    /** Bis dahin nicht nachführen (nach Laden oder Springen) */
    private var settleUntil = 0L

    /** Hier soll Ton laufen; hält ihn das System an (Kopfhörer ab), fällt es daran auf */
    private var expectPlaying = false

    /** Ein Anruf hat den Ton angehalten: danach gleich angleichen */
    private var interrupted = false
    private var exact: Job? = null
    private var stream: Job? = null
    private var deniedShown = false

    override val busy get() = room.value.mode == Mode.LISTEN && !room.value.held && host.let { it != null && (it.playing || it.loading) }
    private val mode get() = room.value.mode
    private val hostName get() = room.value.hostName

    init {
        begin()
        player.follow(true)
        listen()
        scope.launch { player.starts.collect { started() } }
        scope.launch {
            var last = now()
            while (true) {
                delay(TICK_MS)
                // Das Handy hat die App eingefroren: Die alte Verbindung ist wahrscheinlich tot
                if (now() - last > FROZEN_MS) listen()
                last = now()
                if (room.value.connected && clock.server() - hostSeen > HOST_TIMEOUT_MS) {
                    env.ended("Die Verbindung zu $hostName ist weg – „Zusammen hören“ beendet")
                    return@launch
                }
                tick()
            }
        }
    }

    private fun listen() {
        room.update { it.copy(connected = false) }
        stream?.cancel()
        stream = scope.launch {
            var tree: JsonElement = JsonNull
            env.db.listen(path).collect { e ->
                when (e) {
                    StreamEvent.Connected -> Unit
                    StreamEvent.Lost -> room.update { it.copy(connected = false) }
                    is StreamEvent.Denied -> {
                        room.update { it.copy(connected = false) }
                        if (!deniedShown) env.say("Zusammen hören: Der Zugriff auf den Raum wurde verweigert.")
                        deniedShown = true
                    }
                    is StreamEvent.Put, is StreamEvent.Patch -> {
                        tree = tree.apply(e)
                        updated(tree)
                    }
                }
            }
        }
    }

    override suspend fun alive() = announce()

    /** Ganzer Eintrag, damit er auch nach einer Lücke wieder stimmt */
    private suspend fun announce() {
        env.db.patch("$path/members/${room.value.uid}", entry(myName, mode))
    }

    // --- Stand des Gastgebers --------------------------------------------------------------------

    private fun updated(tree: JsonElement) {
        if (tree.str("host") == null) return env.ended("$hostName hat „Zusammen hören“ beendet")
        val state = HostState.parse(tree.at("state"))
        val before = host
        val time = clock.server()
        hostSeen = maxOf(hostSeen, tree.num("hostSeen")?.toLong() ?: 0, minOf(state?.at ?: 0, time))
        room.update {
            it.copy(hostName = tree.str("hostName") ?: it.hostName, perms = Perms.parse(tree.at("perms")), members = parseMembers(tree.at("members")), connected = true)
        }
        val queue = tree.at("queue")
        val queueChanged = queue != rawQueue
        if (queueChanged) {
            rawQueue = queue
            start = queue.num("start")?.toInt() ?: 0
            tracks = queue.at("items").asList().mapNotNull(::parseTrack)
            keys = tracks.map { it.key }
        }
        host = state
        if (state == null) return tick()
        val changed = before == null || state.seq != before.seq || state.key != before.key
        if (!changed) {
            if (queueChanged) tick()
            return
        }
        // Echter Sprung → sofort angleichen; nur nachgemeldete Abweichung (beim Gastgeber hat das Netz
        // gestockt) → sanft nachführen
        val jump = before == null || state.key != before.key || state.playing != before.playing || state.loading != before.loading ||
            abs(state.expected(time) - before.expected(time)) > 0.8
        exact?.cancel()
        if (state.at > time) {
            // Auf einen gemeinsamen Zeitpunkt geplant
            exact = scope.launch {
                delay(state.at - clock.server())
                tick(exact = true)
            }
            if (state.key != before?.key) tick()
        } else {
            tick(exact = jump)
        }
    }

    /** Warteschlange des Gastgebers mit seinem Song an der richtigen Stelle; fehlt er, steht er allein da */
    private fun hostQueue(s: HostState): PlayQueue {
        val at = resolve(keys, (s.index ?: 0) - start, s.key) ?: return PlayQueue(listOf(s.track!!), 0, original = listOf(s.track))
        return PlayQueue(tracks, at, original = tracks)
    }

    // --- Nachführen -------------------------------------------------------------------------------

    /**
     * Dem Gastgeber folgen. [exact] = genau jetzt ist der geplante Zeitpunkt (oder ein neuer Stand,
     * ein Songstart): Play/Pause und Stelle sofort angleichen. Sonst sanft über das Tempo.
     */
    private fun tick(exact: Boolean = false) {
        @Suppress("NAME_SHADOWING") var exact = exact
        val s = host ?: return
        val track = s.track
        val time = clock.server()
        if (track == null) {
            if (mode == Mode.REMOTE) player.mirror(PlayQueue(), false, false, 0.0) else if (loaded != null) play(false)
            loaded = null
            return
        }
        val missing = track.source == Track.LOCAL
        if (room.value.missing != missing) room.update { it.copy(missing = missing) }
        if (mode == Mode.REMOTE || missing) {
            loaded = null
            return player.mirror(hostQueue(s), s.running, s.loading, s.expected(time))
        }
        if (loaded != s.key || player.queue.current?.key != loaded) return load(s, s.expected(time))
        val queue = hostQueue(s)
        if (player.queue != queue) {
            if (player.queue.shuffle || player.queue.repeat != queue.repeat) env.say("Im Raum bestimmt $hostName die Reihenfolge.")
            player.updateQueue(queue)
        }

        val duration = player.duration
        val expected = s.expected(time, duration)
        val live = player.live
        // Lädt, geht nicht oder ein Anruf läuft: Das betrifft nur dieses Handy, weiter geht es danach
        if (live.suppressed) interrupted = true
        if (live.loading || live.suppressed || player.failed) return
        if (interrupted && s.at <= time) exact = true
        interrupted = false
        if (room.value.held) {
            if (live.playing) play(false)
            return
        }
        // Etwas früher fertig als der Gastgeber: auf seinen nächsten Song warten
        if (!live.playing && duration > 0 && live.position >= duration - 0.3) {
            expectPlaying = false
            if (s.running && expected > duration - 1.5) return
        }
        if (s.running && expectPlaying && !live.playing) {
            env.say("Hier angehalten – mit Play hörst du wieder mit")
            expectPlaying = false
            return room.update { it.copy(held = true) }
        }
        if (!exact && s.at > time) return

        val diff = live.position - expected
        if (exact) {
            if (abs(diff) > 0.15) seek(expected, s.running)
            play(s.running)
            player.speed = 1f
            refine = 2
            settleUntil = now() + SETTLE_MS
            return
        }
        if (now() < settleUntil) return
        if (s.running != live.playing) {
            if (abs(diff) > 0.3) seek(expected, s.running)
            play(s.running)
            refine = 2
            settleUntil = now() + SETTLE_MS
            return
        }
        if (!s.running) return
        if (measureSeek) {
            measureSeek = false
            seekCost = (seekCost - diff * 0.7).coerceIn(0.0, 3.0)
        }
        if (refine > 0) {
            // Über das Tempo dauert eine halbe Sekunde zehn Sekunden, so lange hört man es doppelt
            refine--
            if (abs(diff) > 0.2) {
                player.speed = 1f
                seek(expected, true)
                settleUntil = now() + SETTLE_MS
                return
            }
            refine = 0
        }
        when (val c = correction(diff)) {
            Correction.Seek -> {
                player.speed = 1f
                seek(expected, true)
                refine = 1
                settleUntil = now() + 2500
            }
            // Winzige Änderungen lohnen nicht, jede kann hörbar sein
            is Correction.Rate -> if (c.rate == 1f || abs(c.rate - (player.speed ?: 1f)) >= 0.01f) player.speed = c.rate
        }
    }

    private fun load(s: HostState, expected: Double) {
        val play = s.running && !room.value.held
        val queue = hostQueue(s)
        // Steht der laufende Song auch in der neuen Warteschlange? Dann ist der nächste oft schon vorgeladen
        val old = loaded?.takeIf { player.queue.current?.key == it && player.live.ready }?.let { resolve(keys, player.queue.index, it) }
        jumped = old != null && queue.tracks === tracks
        val duration = s.track?.duration ?: 0.0
        var position = if (play) expected + (if (jumped) jumpCost else loadCost) else expected
        if (duration > 0) position = position.coerceIn(0.0, (duration - 1).coerceAtLeast(0.0))
        player.speed = 1f
        if (jumped) {
            player.updateQueue(queue.copy(index = old!!))
            player.jump(queue.index, position, play)
        } else {
            player.load(queue, position, play)
        }
        loaded = s.key
        loadStarted = if (play) now() else null
        expectPlaying = play
        measureSeek = false
        settleUntil = now() + 2500
    }

    /** Song läuft an: Ladezeit merken und sofort angleichen */
    private fun started() {
        if (loaded == null) return
        loadStarted?.let { since ->
            val took = ((now() - since) / 1000.0).coerceIn(0.05, 5.0)
            if (jumped) jumpCost = (jumpCost + took) / 2 else loadCost = (loadCost + took) / 2
        }
        loadStarted = null
        tick(exact = true)
    }

    private fun play(on: Boolean) {
        if (!on) loadStarted = null
        expectPlaying = on
        player.setPlaying(on)
    }

    private fun seek(position: Double, running: Boolean) {
        player.seek(if (running) position + seekCost else position)
        measureSeek = running
    }

    // --- Bedienung ------------------------------------------------------------------------------------

    override fun intercept(command: PlayerCommand): Boolean {
        val r = room.value
        val silent = r.mode == Mode.REMOTE || r.missing
        fun key(i: Int) = player.queue.tracks.getOrNull(i)?.key.orEmpty()
        when (command) {
            PlayerCommand.Play -> {
                val running = host?.running == true
                when {
                    r.held -> resume()
                    running && !silent -> tick(exact = true)
                    !running -> request(Cmd.Play)
                }
            }
            PlayerCommand.Pause ->
                if (r.perms.control || silent) request(Cmd.Pause) else {
                    play(false)
                    room.update { it.copy(held = true) }
                    env.say("Nur bei dir angehalten – mit Play hörst du wieder mit")
                }
            is PlayerCommand.Seek -> if (request(Cmd.Seek(command.seconds.coerceAtLeast(0.0)))) player.showPosition(command.seconds)
            PlayerCommand.Next -> request(Cmd.Next)
            PlayerCommand.Previous -> request(Cmd.Prev)
            is PlayerCommand.Jump -> request(Cmd.Jump(command.index + start, key(command.index)))
            is PlayerCommand.Move -> request(Cmd.Move(command.from + start, command.to + start, key(command.from)))
            is PlayerCommand.Remove -> request(Cmd.Remove(command.index + start, key(command.index)))
            PlayerCommand.Clear -> request(Cmd.Clear)
            is PlayerCommand.Add -> add(command.tracks, command.next)
            // Eigene Listen gibt es im Raum nicht: der angetippte Song kommt in die gemeinsame Warteschlange
            is PlayerCommand.PlayList -> add(listOfNotNull(command.tracks.getOrNull(command.index)), next = false)
        }
        return true
    }

    private fun resume() {
        room.update { it.copy(held = false) }
        expectPlaying = false
        tick(exact = true)
    }

    private fun add(list: List<Track>, next: Boolean) {
        val shareable = list.filter { it.source != Track.LOCAL }.take(100)
        if (shareable.isEmpty()) return later("Eigene Dateien können die anderen nicht hören.")
        request(Cmd.Add(shareable.map(::forFriend), next), if (shareable.size == 1) "„${shareable[0].title}“ an $hostName geschickt" else "${shareable.size} Songs an $hostName geschickt")
    }

    /** Wunsch an den Gastgeber, wenn die Rechte reichen */
    private fun request(cmd: Cmd, note: String? = null): Boolean {
        if (!cmd.allowed(room.value.perms)) {
            val what = when (cmd) {
                is Cmd.Add -> "Songs hinzufügen"
                is Cmd.Move, is Cmd.Remove, Cmd.Clear -> "die Warteschlange ändern"
                else -> "die Wiedergabe steuern"
            }
            later("In diesem Raum darf nur $hostName $what.")
            return false
        }
        scope.launch {
            try {
                env.db.push("$path/commands/${room.value.uid}", JsonObject(cmd.toJson() + ("at" to Rtdb.SERVER_TIME)))
                note?.let(env.say)
            } catch (e: IOException) {
                env.say("Nicht angekommen. ${hint(e)}")
            }
        }
        return true
    }

    /** Menüs melden gleich noch „Hinzugefügt“ – diese Meldung soll danach kommen */
    private fun later(text: String) {
        scope.launch {
            delay(150)
            env.say(text)
        }
    }

    fun setMode(mode: Mode) {
        if (mode == room.value.mode) return
        room.update { it.copy(mode = mode, held = false) }
        loaded = null
        tick()
        scope.launch { quietly("Modus melden") { announce() } }
        env.say(if (mode == Mode.LISTEN) "Du hörst jetzt selbst mit" else "Nur Fernbedienung: hier läuft kein Ton")
    }

    // --- Verlassen ----------------------------------------------------------------------------------------

    /** Eigene Warteschlange zurück, pausiert */
    override fun giveBack() {
        player.setPlaying(false)
        player.follow(false)
        player.restore(saved, savedPosition)
    }

    override suspend fun remove() = remove(env.db, room.value.code, room.value.uid)

    companion object {
        private const val TICK_MS = 250L
        private const val SETTLE_MS = 1200L
        private const val FROZEN_MS = 10_000L

        private fun entry(name: String, mode: Mode) = buildJsonObject {
            put("name", name)
            put("mode", mode.key)
            put("lastSeen", Rtdb.SERVER_TIME)
        }

        private suspend fun remove(db: Rtdb, code: String, uid: String) {
            // Erst die Befehle: ohne Mitgliedschaft darf ich sie nicht mehr löschen
            ActiveRoom.cleanUp { db.delete("rooms/$code/commands/$uid") }
            db.delete("rooms/$code/members/$uid")
        }

        suspend fun join(env: RoomEnv, code: String, uid: String, name: String, hostName: String, mode: Mode, clock: RoomClock): GuestRoom {
            env.db.put("rooms/$code/members/$uid", entry(name, mode))
            val queue = env.player.queue
            val position = env.player.live.position
            return GuestRoom(env, Room(code, false, uid, hostName, clock, mode, connected = false), name, queue, position)
        }

        suspend fun cleanUp(db: Rtdb, code: String, uid: String) = ActiveRoom.cleanUp { remove(db, code, uid) }
    }
}
