package app.wavely.android.feature.together

import app.wavely.android.core.model.Track
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerCommand
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Gegenstelle für die App im Android-Emulator (`TestServerReceiver` im Debug-Bau): öffnet einen Raum am
 * Database-Emulator, schreibt den Code nach `WAVELY_TEST_PHONE` und spielt eine Minute lang Gastgeber.
 */
class PhoneTest : RoomTest() {
    private val file = System.getenv("WAVELY_TEST_PHONE")

    @Test
    fun hostForPhone() = runBlocking {
        assumeTrue(file != null && rtdbUrl != null && System.getenv("WAVELY_TEST_ROOM") == null)
        val log = File(file!!)
        val host = Device("Hanna", 0, 100)
        val list = listOf("dQw4w9WgXcQ" to 213.0, "9bZkp7q19f0" to 252.0, "kJQP7kiw5Fk" to 282.0).map { (id, d) -> Track(Track.YOUTUBE, id, "Song $id", "Test", duration = d) }
        ui {
            host.player.load(PlayQueue(list, 0, original = list), 20.0, true)
            host.together.open()
        }
        until("Raum") { host.room != null }
        ui { host.together.setPerms(Perms(control = true, order = true)) }
        log.writeText("code=${host.room!!.code}\n")
        until("Handy dabei", 60) { host.together.withOthers() }
        val steps = mapOf(12 to PlayerCommand.Pause, 15 to PlayerCommand.Play, 22 to PlayerCommand.Seek(100.0), 30 to PlayerCommand.Next, 42 to PlayerCommand.Seek(244.0))
        for (tick in 0 until 120) {
            if (tick % 2 == 0) steps[tick / 2]?.let { ui { host.player.press(it) } }
            ui { log.appendText("server=${host.room!!.clock.server()} pos=${host.player.position} playing=${host.player.sounding} song=${host.player.current?.id}\n") }
            delay(500)
        }
        assertClosed(host)
    }

    /** Umgekehrt: tritt eine halbe Minute dem Raum `WAVELY_TEST_ROOM` bei, den die App geöffnet hat */
    @Test
    fun memberForPhone() = runBlocking {
        val code = System.getenv("WAVELY_TEST_ROOM")
        assumeTrue(file != null && rtdbUrl != null && code != null)
        val log = File(file!!)
        val max = Device("Max", 0, 300)
        ui { max.together.join(code!!) }
        until("dabei: ${max.shown}") { max.room?.connected == true }
        log.writeText("")
        for (tick in 0 until 70) {
            if (tick == 20) ui { max.player.press(PlayerCommand.Add(listOf(Track(Track.YOUTUBE, "kJQP7kiw5Fk", "Despacito", "Luis Fonsi", duration = 282.0)), true)) }
            ui { log.appendText("server=${max.room!!.clock.server()} pos=${max.player.position} playing=${max.player.sounding} song=${max.player.current?.id}\n") }
            delay(500)
        }
        ui { max.together.leave() }
        until("weg") { max.room == null }
    }

    private suspend fun assertClosed(host: Device) {
        ui { host.together.leave() }
        until("zu") { host.room == null }
    }
}
