package app.wavely.android.feature.together

import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.feature.friends.FriendException
import app.wavely.android.player.PlayerCommand
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rechte, Fernbedienung, Einladen und Verlassen */
class MembersTest : RoomTest() {
    @Test
    fun rightsAndRequests() = runBlocking {
        val host = open()
        val guest = join(host)
        synced(host, guest)
        ui { guest.player.press(PlayerCommand.Next) }
        guest.expect("In diesem Raum darf nur Hanna die Wiedergabe steuern.")
        ui { guest.player.press(PlayerCommand.Remove(3)) }
        guest.expect("In diesem Raum darf nur Hanna die Warteschlange ändern.")

        val wish = Track(Track.YOUTUBE, "wunsch", "Wunsch", duration = 100.0)
        ui { guest.player.press(PlayerCommand.PlayList(listOf(songs[0], wish), 1)) }
        host.expect("Max hat „Wunsch“ hinzugefügt")
        guest.expect("„Wunsch“ an Hanna geschickt")
        until("Wunsch in der gemeinsamen Warteschlange") { guest.player.queue.tracks.lastOrNull()?.id == "wunsch" }
        assertEquals("song0", host.player.current?.id)
        ui { guest.player.press(PlayerCommand.Add(listOf(Track(Track.LOCAL, "/x/y.mp3", "Datei")), true)) }
        guest.expect("Eigene Dateien können die anderen nicht hören.")

        // Ohne Steuerrecht pausiert nur Max
        ui { guest.player.press(PlayerCommand.Pause) }
        until("nur hier angehalten") { guest.room!!.held && !guest.player.playing }
        delay(800)
        assertTrue(host.player.sounding && !guest.player.playing)
        ui { guest.player.press(PlayerCommand.Play) }
        synced(host, guest)

        ui { host.together.setPerms(Perms(add = true, control = true, order = true)) }
        until("Rechte angekommen") { guest.room!!.perms.control && guest.room!!.perms.order }
        ui { guest.player.press(PlayerCommand.Remove(3)) }
        until("entfernt") { host.player.queue.tracks.none { it.id == "song3" } && guest.player.queue.tracks.none { it.id == "song3" } }
        ui { guest.player.press(PlayerCommand.Pause) }
        until("Pause für alle") { !host.player.playing && !guest.player.playing }
        assertFalse(guest.room!!.held)
        ui { guest.player.press(PlayerCommand.Play) }
        synced(host, guest)
        ui { guest.player.press(PlayerCommand.Jump(2)) }
        until("Song gewählt") { host.player.current?.id == "song2" }
        synced(host, guest)
        // Erledigte Wünsche bleiben nicht liegen
        until("Wünsche gelöscht") { host.db.get("rooms/${host.room!!.code}/commands") == JsonNull }
    }

    @Test
    fun remoteControl() = runBlocking {
        val host = open()
        val remote = join(host, mode = Mode.REMOTE)
        ui { host.together.setPerms(Perms(control = true)) }
        until("zeigt mit an") { remote.player.mirrored && remote.player.shownPlaying && abs(remote.player.position - host.player.position) < 0.5 && remote.room!!.perms.control }
        ui { remote.player.press(PlayerCommand.Pause) }
        until("Pause") { !host.player.playing && !remote.player.shownPlaying }
        ui { remote.player.press(PlayerCommand.Seek(50.0)) }
        until("gespult") { host.player.position == 50.0 }
        ui { remote.player.press(PlayerCommand.Play) }
        ui { remote.together.setMode(Mode.LISTEN) }
        synced(host, remote)
        until("Modus gemeldet") { host.room!!.members.single().mode == Mode.LISTEN }
        ui { remote.together.setMode(Mode.REMOTE) }
        until("still") { remote.player.mirrored }
    }

    @Test
    fun leavingAndClosing() = runBlocking {
        val host = open()
        val guest = join(host)
        val code = host.room!!.code
        synced(host, guest)
        ui { guest.together.leave() }
        until("weg") { guest.room == null && host.room!!.members.isEmpty() }
        guest.expect("„Zusammen hören“ beendet")
        assertEquals(listOf("song4"), guest.player.queue.tracks.map { it.id })
        assertEquals(33.0, guest.player.position, 0.0)
        assertFalse(guest.player.playing || guest.player.following)
        assertNull(guest.player.onCommand)
        assertNull(guest.player.speed)
        assertFalse(host.together.withOthers())

        ui { guest.together.join(code) }
        until("wieder dabei") { guest.room?.connected == true }
        synced(host, guest)
        // Abmelden beendet den Raum
        ui { host.login.value = null }
        until("Raum zu") { host.room == null && guest.room == null }
        guest.expect("Hanna hat „Zusammen hören“ beendet")
        assertEquals(33.0, guest.player.position, 0.0)
        assertEquals(JsonNull, guest.db.get("rooms/$code"))
        ui { guest.together.join(code) }
        guest.expect("Diesen Raum gibt es nicht (mehr).")
        ui { guest.together.join("ABC") }
        guest.expect("Der Code hat 6 Zeichen.")
    }

    @Test
    fun invitations() = runBlocking {
        val host = Device("Hanna", 0, 100)
        val sent = mutableListOf<String>()
        ui { host.together.invite({ throw FriendException("Nicht so schnell") }) { _, code -> code } }
        host.expect("Nicht so schnell")
        assertNull("kein Raum ohne Einladung", host.room)
        ui {
            host.together.invite({}) { _, code ->
                sent += code
                "Einladung geschickt"
            }
        }
        host.expect("Einladung geschickt")
        assertEquals(host.together.hostedCode, sent.single())
        val guest = join(host)
        ui { guest.together.invite({}) { _, _ -> "nie" } }
        guest.expect("Verlass den Raum zuerst")
        ui { host.together.join(host.together.hostedCode!!) }
        // Leere Warteschlange beim Gastgeber: der erste Wunsch wird angenommen
        ui { guest.player.press(PlayerCommand.Add(listOf(songs[0]), false)) }
        until("Song da") { host.player.current?.id == "song0" }
        ui { host.player.press(PlayerCommand.Play) }
        synced(host, guest)
        assertEquals(null, host.db.get("rooms/${sent[0]}").at("state", "track", "path"))
    }
}
