package app.wavely.android.feature.together

import app.wavely.android.player.PlayerCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Anruf, Kopfhörer ab, Internet weg, App beendet */
class InterruptionTest : RoomTest() {
    @Test
    fun systemPauseOnlyHere() = runBlocking {
        val host = open()
        val guest = join(host)
        synced(host, guest)
        delay(2000)
        // Kopfhörer abgezogen
        ui { guest.player.systemPause() }
        guest.expect("Hier angehalten")
        delay(700)
        assertTrue(host.player.sounding && !guest.player.playing)
        ui { host.player.press(PlayerCommand.Next) }
        until("Song vorbereitet") { guest.player.current?.id == "song1" }
        delay(500)
        assertFalse("bleibt still", guest.player.playing)
        ui { guest.player.press(PlayerCommand.Play) }
        synced(host, guest, seconds = 4)
        // Anruf: danach wieder im Takt
        until("Song 2") { guest.player.current?.id == "song2" && guest.player.sounding }
        ui { guest.player.suppressed = true }
        delay(1500)
        ui { guest.player.suppressed = false }
        synced(host, guest)
        assertFalse(guest.room!!.held)
    }

    @Test
    fun connectionLost() = runBlocking {
        assumeTrue(fake != null)
        val host = open()
        val guest = join(host)
        synced(host, guest)
        fake!!.offline = { it == guest.token }
        fake.cut()
        until("getrennt") { guest.room?.connected == false }
        delay(1000)
        assertTrue("Musik läuft weiter", guest.player.sounding)
        ui { host.player.press(PlayerCommand.Jump(2)) }
        fake.offline = { false }
        until("wieder verbunden") { guest.room?.connected == true }
        synced(host, guest)

        // Gastgeber kurz weg: Der neueste Stand wird nachgeholt
        fake.offline = { it == host.token }
        fake.cut()
        ui { host.player.jump(3, 0.0, true) }
        delay(1500)
        fake.offline = { false }
        until("nachgeholt") { guest.player.current?.id == "song3" }
        synced(host, guest)
    }

    @Test
    fun appWasKilled() = runBlocking {
        val host = open()
        val guest = join(host)
        until("Mitglied") { host.room!!.members.isNotEmpty() }
        // Neuer Start mit denselben Dateien: eigene Warteschlange zurück, Eintrag im Raum weg
        val again = Device("Max", 0, 100, guest.files)
        until("aufgeräumt") { host.room!!.members.isEmpty() }
        assertEquals("song4", again.player.current?.id)
        assertEquals(33.0, again.player.position, 0.0)
        val code = host.room!!.code
        Device("Hanna", 0, 100, host.files)
        until("Raum weg") { again.db.get("rooms/$code") == JsonNull }
    }
}
