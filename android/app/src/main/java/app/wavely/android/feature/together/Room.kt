package app.wavely.android.feature.together

import android.util.Log
import app.wavely.android.core.Problem
import app.wavely.android.player.PlayerCommand
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

/** Eigene Uhr (läuft auch im Standby gleichmäßig) und ihr Abstand zur Server-Uhr */
class RoomClock(val local: () -> Long, var offset: Long) {
    fun server() = local() + offset
}

/** Was die Oberfläche vom Raum wissen muss */
data class Room(
    val code: String,
    val hosting: Boolean,
    val uid: String,
    val hostName: String,
    val clock: RoomClock,
    val mode: Mode = Mode.LISTEN,
    val perms: Perms = Perms(),
    val members: List<Member> = emptyList(),
    /** Verbindung zum Raum steht */
    val connected: Boolean = true,
    /** Mitglied: nur auf diesem Handy angehalten */
    val held: Boolean = false,
    /** Mitglied: Der laufende Song ist eine Datei auf dem Gerät des Gastgebers */
    val missing: Boolean = false,
) {
    /** Mitglieder ohne lange Stille; man selbst zählt immer */
    val active: List<Member> get() = clock.server().let { now -> members.filter { now - it.lastSeen < MEMBER_TIMEOUT_MS || it.uid == uid } }

    /** Hört gerade mindestens eine weitere Person zu? */
    val withOthers: Boolean get() = if (hosting) active.any { it.uid != uid } else connected
}

/** Zeile in „Wer ist dabei“; [mode] `null` = Gastgeber oder Hinweis */
data class Person(val text: String, val mode: Mode?)

/** Zuerst der Gastgeber, dann die Mitglieder, man selbst mit „(du)“ */
fun people(r: Room): List<Person> = buildList {
    add(Person("${r.hostName.ifEmpty { "Gastgeber" }}${if (r.hosting) " (du)" else ""} · Gastgeber", null))
    val active = r.active
    if (active.isEmpty()) add(Person("Noch niemand dabei", null))
    active.forEach { m -> add(Person("${m.name}${if (m.uid == r.uid) " (du)" else ""} · ${if (m.mode == Mode.LISTEN) "hört mit" else "Fernbedienung"}", m.mode)) }
}

/** Was beide Rollen brauchen */
internal class RoomEnv(
    val db: Rtdb,
    val player: RoomPlayer,
    val scope: CoroutineScope,
    val say: (String) -> Unit,
    /** Raum von sich aus verlassen, mit Begründung */
    val ended: (String) -> Unit,
    /** Handy wach halten, solange gemeinsam Musik läuft */
    val keepAwake: (Boolean) -> Unit,
)

/** Ein offener Raum, als Gastgeber oder Mitglied. Nur im UI-Thread. */
internal abstract class ActiveRoom(protected val env: RoomEnv, first: Room) {
    val room = MutableStateFlow(first)
    protected val clock = first.clock
    protected val path = "rooms/${first.code}"
    protected val player = env.player
    protected val scope: CoroutineScope = env.scope + SupervisorJob(env.scope.coroutineContext.job)
    private var busyAt = clock.local()

    protected fun now() = clock.local()

    fun uses(env: RoomEnv) = this.env === env

    /** Läuft gerade gemeinsam Musik auf diesem Handy? */
    protected abstract val busy: Boolean
    abstract fun intercept(command: PlayerCommand): Boolean

    /** Lebenszeichen, alle 30 s */
    protected abstract suspend fun alive()

    /** In der Datenbank aufräumen */
    protected abstract suspend fun remove()

    /** Player wieder normal benutzen */
    protected abstract fun giveBack()

    protected fun begin() {
        player.onCommand = ::intercept
        player.speed = 1f
        env.keepAwake(true)
        scope.launch {
            var round = 0
            while (true) {
                delay(ALIVE_MS)
                if (busy) busyAt = now()
                env.keepAwake(now() - busyAt < AWAKE_MS)
                quietly("Lebenszeichen") { alive() }
                // Uhren laufen über Stunden auseinander
                if (++round % 20 == 0) quietly("Uhrzeit") { clock.offset = env.db.serverOffset(room.value.uid, clock.local) }
            }
        }
    }

    /** Sofort den Player zurückgeben, dann den Raum aufräumen. `false`: keine Verbindung, später nachholen */
    suspend fun close(): Boolean {
        scope.cancel()
        env.keepAwake(false)
        player.onCommand = null
        player.speed = null
        giveBack()
        return cleanUp { remove() }
    }

    protected suspend fun quietly(what: String, block: suspend () -> Unit) = try {
        block()
        true
    } catch (e: IOException) {
        Log.w("Wavely", "Zusammen hören: $what", e)
        false
    }

    companion object {
        const val ALIVE_MS = 30_000L

        /** Nach fünf Minuten Pause darf das Handy schlafen */
        const val AWAKE_MS = 5 * 60_000L

        /** Schon weg (die Regeln verweigern es dann) zählt als erledigt */
        suspend fun cleanUp(block: suspend () -> Unit): Boolean = try {
            block()
            true
        } catch (_: Rtdb.Denied) {
            true
        } catch (e: IOException) {
            Log.w("Wavely", "Raum aufräumen", e)
            false
        }

        fun hint(e: IOException) = Problem.classify(e).hint("Wavely")
    }
}
