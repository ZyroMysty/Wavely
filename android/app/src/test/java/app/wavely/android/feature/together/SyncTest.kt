package app.wavely.android.feature.together

import app.wavely.android.player.PlayerCommand
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gleichlauf */
class SyncTest : RoomTest() {
    @Test
    fun staysInSync() = runBlocking {
        val host = open()
        val guest = join(host)
        guest.expect("Du hörst jetzt mit Hanna zusammen")
        synced(host, guest)
        assertTrue(host.together.withOthers() && guest.together.withOthers())
        assertEquals(songs.map { it.key }, guest.player.queue.tracks.map { it.key })

        // Pause: beide zum selben Zeitpunkt an derselben Stelle
        ui { host.player.press(PlayerCommand.Pause) }
        assertTrue("erst zum geplanten Zeitpunkt", host.player.playing)
        var hostStopped = 0L
        var guestStopped = 0L
        until("Pause bei beiden") {
            if (!host.player.playing && hostStopped == 0L) hostStopped = System.nanoTime()
            if (!guest.player.playing && guestStopped == 0L) guestStopped = System.nanoTime()
            hostStopped > 0 && guestStopped > 0
        }
        assertTrue("${(hostStopped - guestStopped) / 1e6} ms", abs(hostStopped - guestStopped) < 80_000_000)
        assertEquals(host.player.position, guest.player.position, 0.2)

        // Spulen in der Pause, dann weiter
        ui { host.player.press(PlayerCommand.Seek(90.0)) }
        until("gespult") { host.player.position == 90.0 && guest.player.position == 90.0 }
        assertFalse(guest.player.playing)
        ui { host.player.press(PlayerCommand.Play) }
        synced(host, guest)

        // Nächster Song, dann von selbst der übernächste
        ui { host.player.press(PlayerCommand.Next) }
        until("Song 1") { guest.player.current?.id == "song1" }
        synced(host, guest, seconds = 5)
        until("Song 2 von selbst") { host.player.current?.id == "song2" && guest.player.current?.id == "song2" }
        synced(host, guest)
        // und es bleibt so
        val worst = (1..20).maxOf {
            delay(100)
            abs(host.player.position - guest.player.position)
        }
        assertTrue("Abweichung $worst", worst < 0.1)
    }

    @Test
    fun failureOfOneMemberStaysLocal() = runBlocking {
        val host = open()
        val lea = join(host, "Lea", -50_000, 300)
        val max = join(host)
        synced(host, max)
        ui { max.player.broken += "song2" }
        ui { host.player.press(PlayerCommand.Jump(2)) }
        until("Fehler bei Max") { max.player.failed }
        synced(host, lea)
        delay(1500)
        assertEquals("song2", host.player.current?.id)
        assertTrue(host.player.sounding && lea.player.sounding)
        assertTrue("Max bleibt stehen", max.player.failed && max.player.current?.id == "song2")
        // Mit dem nächsten Song ist auch Max wieder dabei
        ui { host.player.press(PlayerCommand.Next) }
        synced(host, max)
    }
}
