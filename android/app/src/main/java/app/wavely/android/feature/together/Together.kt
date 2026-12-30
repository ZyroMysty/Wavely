package app.wavely.android.feature.together

import android.util.Log
import app.wavely.android.account.Session
import app.wavely.android.core.Messages
import app.wavely.android.core.str
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.feature.friends.Friends
import app.wavely.android.feature.friends.newCode
import app.wavely.android.player.Resume
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/**
 * „Zusammen hören“ (Vorlage `native/src/together.rs`): Ein Gastgeber öffnet einen Raum mit Code, andere
 * treten bei und hören im Gleichlauf mit – oder sind nur Fernbedienung. Es fließt kein Ton durchs
 * Netz, jedes Gerät lädt den Song selbst. Nur im UI-Thread benutzen.
 */
class Together(
    val login: StateFlow<Session?>,
    private val db: Rtdb,
    private val player: RoomPlayer,
    private val files: JsonFiles,
    private val messages: Messages,
    private val scope: CoroutineScope,
    /** Gleichmäßige Uhr in ms, auch im Standby */
    private val now: () -> Long,
    private val keepAwake: (Boolean) -> Unit = {},
    /** Raum auf oder zu (Freunde sehen das) */
    private val roomChanged: () -> Unit = {},
) {
    private val active = MutableStateFlow<ActiveRoom?>(null)

    /** Der offene Raum */
    @OptIn(ExperimentalCoroutinesApi::class)
    val room: StateFlow<Room?> = active.flatMapLatest { it?.room ?: flowOf(null) }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _busy = MutableStateFlow(false)

    /** Raum wird gerade geöffnet oder betreten */
    val busy = _busy.asStateFlow()

    /** Öffnen, Beitreten und Verlassen nacheinander */
    private val lock = Mutex()

    /** Offener Raum für den Fall, dass die App beendet wird; bei Mitgliedern mit der eigenen Warteschlange */
    @Serializable
    private data class Stored(val code: String, val uid: String, val host: Boolean, val queue: Resume? = null)

    fun start() {
        files.read<Stored>(FILE)?.let { old ->
            old.queue?.let { if (!player.live.playing) player.restore(it.toQueue(), it.position) }
            scope.launch {
                login.first { it?.uid == old.uid }
                lock.withLock { if (active.value == null) finish(old) }
            }
        }
        scope.launch { login.collect { me -> if (active.value.let { it != null && it.room.value.uid != me?.uid }) lock.withLock { leaveNow() } } }
    }

    private suspend fun finish(old: Stored) {
        if (if (old.host) HostRoom.cleanUp(db, old.code) else GuestRoom.cleanUp(db, old.code, old.uid)) files.delete(FILE)
    }

    /** Gerade mit mindestens einer weiteren Person im Raum? (Wochen-Challenge „zusammen hören“) */
    fun withOthers(): Boolean = active.value?.room?.value?.withOthers == true

    /** Code, wenn ich Gastgeber bin */
    val hostedCode: String? get() = active.value?.room?.value?.takeIf { it.hosting }?.code

    // --- Öffnen und Beitreten ----------------------------------------------------------------------

    /** Raum öffnen, andere hören mit */
    fun open() = connect("Der Raum konnte nicht geöffnet werden", ::open) { me -> openNow(me) }

    private suspend fun openNow(me: Session): String {
        leaveNow()
        val clock = RoomClock(now, db.serverOffset(me.uid, now))
        repeat(3) { round ->
            val code = newCode(6)
            try {
                val room = HostRoom.open(env(), code, me.uid, Friends.shortName(me.name), clock)
                entered(room, Stored(code, me.uid, host = true))
                return code
            } catch (e: Rtdb.Denied) {
                // Den Code hat gerade jemand anderes
                if (round == 2) throw e
            }
        }
        error("unerreichbar")
    }

    /** Einem Raum beitreten: Code oder Einladungslink */
    fun join(input: String, mode: Mode = Mode.LISTEN) {
        val code = roomCode(input)
        if (code.length != 6) return messages.show("Der Code hat 6 Zeichen.")
        connect("Beitreten hat nicht geklappt", { join(input, mode) }) { me ->
            if (active.value?.room?.value?.code == code) return@connect
            val clock = RoomClock(now, db.serverOffset(me.uid, now))
            val found = db.get("rooms/$code")
            val host = found.str("host") ?: return@connect messages.show("Diesen Raum gibt es nicht (mehr).")
            if (host == me.uid) return@connect messages.show("Das ist dein eigener Raum.")
            leaveNow()
            val hostName = found.str("hostName") ?: "Jemand"
            val room = GuestRoom.join(env(), code, me.uid, Friends.shortName(me.name), hostName, mode, clock)
            entered(room, Stored(code, me.uid, host = false, Resume.of(room.saved, room.savedPosition)))
            messages.show(if (mode == Mode.LISTEN) "Du hörst jetzt mit $hostName zusammen" else "Du bist jetzt Fernbedienung für $hostName")
        }
    }

    private fun connect(failed: String, again: () -> Unit, task: suspend (Session) -> Unit) {
        val me = login.value ?: return messages.show("Bitte zuerst im Wavely-Konto anmelden.")
        scope.launch {
            lock.withLock {
                _busy.value = true
                try {
                    task(me)
                } catch (e: IOException) {
                    Log.w("Wavely", failed, e)
                    messages.show("$failed. ${ActiveRoom.hint(e)}", "Nochmal", again)
                } finally {
                    _busy.value = false
                }
            }
        }
    }

    private fun env(): RoomEnv {
        lateinit var env: RoomEnv
        env = RoomEnv(db, player, scope, { messages.show(it) }, { why ->
            scope.launch {
                lock.withLock {
                    // Inzwischen kann schon ein anderer Raum offen sein
                    if (active.value?.uses(env) == true) {
                        messages.show(why)
                        leaveNow()
                    }
                }
            }
        }, keepAwake)
        return env
    }

    private fun entered(room: ActiveRoom, stored: Stored) {
        active.value = room
        files.write(FILE, stored)
        roomChanged()
    }

    // --- Verlassen --------------------------------------------------------------------------------------

    fun leave() {
        scope.launch {
            lock.withLock { if (leaveNow()) messages.show("„Zusammen hören“ beendet") }
        }
    }

    private suspend fun leaveNow(): Boolean = withContext(NonCancellable) {
        val room = active.value ?: return@withContext false
        active.value = null
        roomChanged()
        // Ohne Internet nicht hängen bleiben; aufgeräumt wird dann beim nächsten Start
        if (withTimeoutOrNull(8000) { room.close() } == true) files.delete(FILE)
        true
    }

    // --- Im Raum -------------------------------------------------------------------------------------------

    fun setPerms(perms: Perms) {
        (active.value as? HostRoom)?.setPerms(perms)
    }

    fun setMode(mode: Mode) {
        (active.value as? GuestRoom)?.setMode(mode)
    }

    /**
     * Einladung an einen Freund: Ist noch kein Raum offen, wird einer geöffnet. [check] und [send]
     * kommen von den Freunden (Spamschutz, Nachricht mit dem Code).
     */
    fun invite(check: () -> Unit, send: suspend (Session, String) -> String) {
        if (active.value is GuestRoom) return messages.show("Du hörst gerade bei jemand anderem mit. Verlass den Raum zuerst.")
        connect("Die Einladung konnte nicht verschickt werden", { invite(check, send) }) { me ->
            val text = try {
                check()
                send(me, hostedCode ?: openNow(me))
            } catch (e: app.wavely.android.feature.friends.FriendException) {
                e.message.orEmpty()
            }
            messages.show(text)
        }
    }

    private companion object {
        const val FILE = "room.json"
    }
}
