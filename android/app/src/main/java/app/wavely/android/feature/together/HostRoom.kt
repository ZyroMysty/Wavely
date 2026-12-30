package app.wavely.android.feature.together

import app.wavely.android.feature.friends.forFriend
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerCommand
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Gastgeber: Hier spielt die Musik, die Mitglieder folgen. Meldet den eigenen Stand, sobald er sich
 * ändert, und führt erlaubte Wünsche aus.
 */
internal class HostRoom private constructor(env: RoomEnv, first: Room, private var published: HostState, private var queueSent: String) : ActiveRoom(env, first) {
    private val stateWriter = Writer("state")
    private val queueWriter = Writer("queue")

    /** Bis dahin ist ein geplanter Befehl unterwegs: nichts nachmelden */
    private var pendingUntil = 0L
    private var due: Job? = null
    private var dueSeek = false
    private var stalledSince: Long? = null
    private val seen = HashSet<String>()

    override val busy get() = player.live.playing

    init {
        begin()
        scope.launch {
            var tree: JsonElement = JsonNull
            env.db.listen("$path/members").collect { e ->
                tree = tree.apply(e)
                val members = parseMembers(tree)
                room.update { r ->
                    r.copy(members = members, connected = when (e) {
                        is StreamEvent.Put, is StreamEvent.Patch -> true
                        StreamEvent.Connected -> r.connected
                        else -> false
                    })
                }
            }
        }
        scope.launch {
            env.db.listen("$path/commands").collect { e -> collectCommands(e).forEach(::received) }
        }
        scope.launch {
            while (true) {
                delay(TICK_MS)
                report()
            }
        }
    }

    // --- Eigenen Stand melden -------------------------------------------------------------

    /** Schreibt immer nur den neuesten Wert; ohne Verbindung wird er nachgeholt */
    private inner class Writer(private val name: String) {
        private val values = Channel<JsonElement>(Channel.CONFLATED)

        init {
            scope.launch {
                for (first in values) {
                    var value = first
                    while (!quietly("$name melden") { env.db.put("$path/$name", value) }) {
                        delay(1000)
                        values.tryReceive().getOrNull()?.let { value = it }
                    }
                }
            }
        }

        fun write(value: JsonElement) {
            values.trySend(value)
        }
    }

    private fun snapshot(): HostState {
        val current = snapshot(player)
        // Kurzes Stocken im selben Song nicht melden, sonst halten alle kurz an
        stalledSince = if (current.loading) stalledSince ?: now() else null
        val short = current.key == published.key && !published.loading && now() - (stalledSince ?: 0) < STALL_MS
        return if (current.loading && short) current.copy(loading = false) else current
    }

    private fun publish(state: HostState, at: Long) {
        published = state.copy(at = at, seq = published.seq + 1)
        stateWriter.write(published.toJson())
    }

    private fun report() {
        if (now() >= pendingUntil) {
            val current = snapshot()
            if (published.outdated(current, clock.server(), player.duration)) publish(current, clock.server())
        }
        val signature = signature(player.queue)
        if (signature != queueSent) {
            queueSent = signature
            queueWriter.write(player.queue.let { queueJson(it.tracks, it.index) })
        }
    }

    override suspend fun alive() {
        env.db.patch(path, buildJsonObject { put("hostSeen", Rtdb.SERVER_TIME) })
    }

    // --- Bedienung --------------------------------------------------------------------------

    /** Play, Pause und Spulen führen alle zum selben Zeitpunkt aus; allein im Raum geht es sofort */
    override fun intercept(command: PlayerCommand): Boolean {
        val live = player.live
        if (!live.ready || !room.value.withOthers) return false
        when (command) {
            PlayerCommand.Play -> schedule(playing = true)
            PlayerCommand.Pause -> if (live.loading) return false else schedule(playing = false)
            is PlayerCommand.Seek -> schedule(seek = command.seconds)
            PlayerCommand.Previous -> if (live.position > 3 || player.queue.index <= 0) schedule(seek = 0.0) else return false
            else -> return false
        }
        return true
    }

    private fun schedule(playing: Boolean? = null, seek: Double? = null) {
        val current = snapshot()
        if (current.track == null) return
        // Noch etwas unterwegs? Dann darauf aufbauen, nicht auf dem Stand davor
        val pending = due?.isActive == true && published.key == current.key
        val base = if (pending) published else current.copy(at = clock.server())
        val at = clock.server() + LEAD_MS
        val target = current.copy(playing = playing ?: base.playing, loading = false, position = seek ?: base.expected(at, player.duration))
        dueSeek = seek != null || (pending && dueSeek)
        publish(target, at)
        pendingUntil = now() + LEAD_MS + 400
        seek?.let(player::showPosition)
        due?.cancel()
        due = scope.launch {
            delay(LEAD_MS)
            // Inzwischen kann der nächste Song laufen
            if (dueSeek && snapshot(player).key == target.key) player.seek(target.position)
            player.setPlaying(target.playing)
        }
    }

    // --- Wünsche der Mitglieder ---------------------------------------------------------------

    private fun received(c: IncomingCommand) {
        if (!seen.add("${c.uid}/${c.id}")) return
        scope.launch { quietly("Befehl löschen") { env.db.delete("$path/commands/${c.uid}/${c.id}") } }
        val cmd = Cmd.parse(c.data) ?: return
        if (!cmd.allowed(room.value.perms)) return
        // Lange liegen geblieben (Handy hat geschlafen): Das will niemand mehr
        val at = (c.data["at"] as? JsonPrimitive)?.content?.toLongOrNull()
        if (at != null && clock.server() - at > COMMAND_MAX_AGE) return
        execute(cmd, room.value.members.firstOrNull { it.uid == c.uid }?.name ?: "Jemand")
    }

    private fun execute(cmd: Cmd, from: String) {
        val q = player.queue
        val keys = q.tracks.map(::sharedKey)
        val ready = player.live.ready
        when (cmd) {
            Cmd.Play -> if (ready) schedule(playing = true) else player.setPlaying(true)
            Cmd.Pause -> if (ready) schedule(playing = false) else player.setPlaying(false)
            is Cmd.Seek -> if (ready) schedule(seek = cmd.position)
            Cmd.Next -> player.next()
            Cmd.Prev -> if (player.live.position > 3 || q.index <= 0) schedule(seek = 0.0) else player.jump(q.index - 1, 0.0, true)
            is Cmd.Jump -> resolve(keys, cmd.index, cmd.key)?.let { player.jump(it, 0.0, true) }
            is Cmd.Add -> {
                player.updateQueue(q.add(cmd.tracks, cmd.next))
                env.say(if (cmd.tracks.size == 1) "$from hat „${cmd.tracks[0].title}“ hinzugefügt" else "$from hat ${cmd.tracks.size} Songs hinzugefügt")
            }
            is Cmd.Move -> resolve(keys, cmd.from, cmd.key)?.let { player.updateQueue(q.move(it, cmd.to.coerceAtMost(keys.lastIndex))) }
            is Cmd.Remove -> resolve(keys, cmd.index, cmd.key)?.let { player.updateQueue(q.remove(it)) }
            Cmd.Clear -> player.updateQueue(q.clear())
        }
    }

    fun setPerms(perms: Perms) {
        val before = room.value.perms
        room.update { it.copy(perms = perms) }
        scope.launch {
            if (quietly("Rechte") { env.db.put("$path/perms", perms.toJson()) }) return@launch
            room.update { it.copy(perms = before) }
            env.say("Das wurde nicht gespeichert – prüfe deine Internetverbindung.")
        }
    }

    // --- Beenden ----------------------------------------------------------------------------------

    override fun giveBack() = Unit

    override suspend fun remove() = env.db.delete(path)

    companion object {
        private const val TICK_MS = 150L
        private const val STALL_MS = 400L
        private const val COMMAND_MAX_AGE = 60_000L

        private fun snapshot(player: RoomPlayer): HostState {
            val live = player.live
            val q = player.queue
            return HostState(q.current?.let(::forFriend), q.index.takeIf { it >= 0 }, live.playing && !live.suppressed, live.loading, live.position)
        }

        private fun signature(q: PlayQueue) = queueWindow(q.tracks.size, q.index).let { w -> "${w.first}|${q.tracks.slice(w).joinToString("|") { it.key }}" }

        /** Raum anlegen; mit eigenem Stand und Warteschlange */
        suspend fun open(env: RoomEnv, code: String, uid: String, name: String, clock: RoomClock): HostRoom {
            val state = snapshot(env.player).copy(at = clock.server(), seq = 1)
            val queue = env.player.queue
            env.db.put("rooms/$code", buildJsonObject {
                put("host", uid)
                put("hostName", name)
                put("perms", Perms().toJson())
                put("hostSeen", Rtdb.SERVER_TIME)
                put("state", state.toJson())
                put("queue", queueJson(queue.tracks, queue.index))
            })
            return HostRoom(env, Room(code, true, uid, name, clock), state, signature(queue))
        }

        suspend fun cleanUp(db: Rtdb, code: String) = ActiveRoom.cleanUp { db.delete("rooms/$code") }
    }
}
