package app.wavely.android.feature.together

import app.wavely.android.account.Session
import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.feature.friends.testToken
import app.wavely.android.player.PlayQueue
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.After

/** Mehrere Geräte mit eigenen Uhren und Ladezeiten in einem Raum; nachgestellt oder am Emulator ([rtdbUrl]) */
abstract class RoomTest {
    protected val fake = if (rtdbUrl == null) FakeRtdb() else null
    private val base = rtdbUrl ?: fake!!.start()
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val run = UUID.randomUUID().toString().take(6)
    protected val songs = List(5) { Track(Track.YOUTUBE, "song$it", "Song $it", "Wer", duration = if (it == 1) 6.0 else 200.0) }

    @After
    fun stop() {
        scope.cancel()
        main.close()
        fake?.stop()
    }

    protected inner class Device(val name: String, clockAhead: Long, loadMs: Long, val files: JsonFiles = JsonFiles(Files.createTempDirectory("wavely").toFile())) {
        val uid = "$name-$run"
        val login = MutableStateFlow<Session?>(Session(uid, "", name, "r", "d"))
        val player = SimPlayer(scope, loadMs)
        val messages = Messages()
        val shown = CopyOnWriteArrayList<String>()
        val token = testToken(uid)
        val db = Rtdb(OkHttpClient(), { token }, base, if (rtdbUrl == null) null else "wavely-cf217")
        val together = Together(login, db, player, files, messages, scope, { System.nanoTime() / 1_000_000 + clockAhead })
        val room get() = together.room.value

        init {
            scope.launch { messages.messages.collect { shown += it.text } }
            scope.launch { together.start() }
        }

        suspend fun expect(text: String) = until("$name: „$text“, aber: $shown") { shown.any { text in it } }
    }

    protected suspend fun until(what: String, seconds: Int = 10, check: suspend () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!withContext(main) { check() }) {
            if (System.nanoTime() > end) throw AssertionError("Nicht eingetreten: $what")
            delay(10)
        }
    }

    protected suspend fun ui(block: suspend () -> Unit) = withContext(main) { block() }

    protected suspend fun synced(host: Device, guest: Device, tolerance: Double = 0.06, seconds: Int = 12) = until("Gleichlauf", seconds) {
        val a = host.player
        val b = guest.player
        a.sounding && b.sounding && a.current?.key == b.current?.key && abs(a.position - b.position) < tolerance
    }

    protected suspend fun open(loadMs: Long = 100): Device {
        val host = Device("Hanna", 0, loadMs)
        ui {
            host.player.load(PlayQueue(songs, 0, original = songs), 20.0, true)
            host.together.open()
        }
        until("Raum offen") { host.room != null }
        return host
    }

    protected suspend fun join(host: Device, name: String = "Max", clockAhead: Long = 3_600_000, loadMs: Long = 700, mode: Mode = Mode.LISTEN): Device {
        val guest = Device(name, clockAhead, loadMs)
        ui {
            guest.player.restore(PlayQueue(listOf(songs[4]), 0, original = listOf(songs[4])), 33.0)
            guest.together.join("wavely://join/${host.room!!.code}", mode)
        }
        until("$name verbunden, aber: ${guest.shown}") { guest.room?.connected == true && host.room!!.members.any { it.uid == guest.uid } }
        return guest
    }
}
