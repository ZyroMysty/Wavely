package app.wavely.android.feature.friends

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.fnvHash
import java.time.LocalDate
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Formate und Texte mit den Beispielen aus `native/src/friends.rs` und `points.rs` */
class FriendsModelTest {
    private fun json(text: String) = AppJson.parseToJsonElement(text)

    @Test
    fun codes() {
        assertEquals("ABCDEFGH", cleanCode(" abcd-efgh "))
        assertEquals("ABCD-EFGH", showCode("ABCDEFGH"))
        val c = newCode(8)
        assertEquals(8, c.length)
        assertTrue(c.all { it in CODE_ALPHABET })
        assertEquals("a_b", pairId("b", "a"))
        assertEquals("a_b", pairId("a", "b"))
        assertEquals("req_a_b", requestId("a", "b"))
    }

    @Test
    fun localTracksStayPrivate() {
        val t = Track("local", "C:\\Musik\\lied.mp3", "Lied", path = "C:\\Musik\\lied.mp3")
        val f = forFriend(t)
        assertNull(f.path)
        assertFalse(trackJson(t).toString().contains("Musik"))
        // Zweimal weitergegeben: bleibt derselbe Song
        assertEquals(f, forFriend(f))
        // FNV-1a mit 32 Bit, zur Basis 36
        assertEquals((0x811c9dc5L).toString(36), fnvHash(""))
        assertEquals((0xe40c292cL).toString(36), fnvHash("a"))
        // Fremde Dateipfade zählen hier nie
        assertNull(parseTrack(json("""{"source":"local","id":"x","path":"/data/geheim"}"""))!!.path)
    }

    @Test
    fun statusAndPosition() {
        val now = 10_000_000L
        assertEquals("Offline", statusText(null, now))
        val a = Activity("Lea", seen = now - 1000)
        assertEquals("Online", statusText(a, now))
        val b = a.copy(track = Track(id = "x", title = "Song", artist = "Band", duration = 200.0), playing = true, position = 10.0, at = now - 20_000)
        assertEquals("Hört gerade: Song – Band", statusText(b, now))
        assertEquals("Pausiert: Song – Band · Zusammen hören offen", statusText(b.copy(playing = false, room = "ABC234"), now))
        assertEquals(30.0, b.livePosition(now), 0.01)
        assertEquals("Offline", statusText(b.copy(seen = now - ONLINE_MS - 1), now))
        assertEquals(0.0, b.copy(position = 199.0).livePosition(now), 0.0)
    }

    @Test
    fun activityRoundTrip() {
        val a = Activity("Lea", 5, Track("youtube", "v", "T", duration = 215.0), true, 40.5, 6, "ABC234")
        assertEquals(setOf("name", "seen", "track", "playing", "position", "at", "room"), a.toJson().keys)
        assertEquals(a, Activity.parse(a.toJson()))
        val empty = Activity("Lea", 5).toJson()
        assertEquals(JsonNull, empty["track"])
        assertEquals(JsonNull, empty["room"])
        assertEquals(Activity(), Activity.parse(JsonNull))
    }

    @Test
    fun messagesParse() {
        val m = Message.parse(
            "id1",
            json("""{ "kind": "playlist", "from": "a", "fromName": "Lea", "to": "b", "at": 5,
                "playlist": { "name": "Mix", "tracks": [{ "source": "youtube", "id": "v1", "title": "T", "duration": 3 }, {"title":"ohne ID"}] } }"""),
        )
        assertEquals("playlist", m.kind)
        assertEquals("Mix", m.playlist!!.name)
        assertEquals(listOf("v1"), m.playlist.tracks.map { it.id })
        assertNull(m.room)
        assertEquals("s1" to "Party", Message.parse("x", json("""{"kind":"shared","shared":{"id":"s1","name":"Party"}}""")).shared)
        assertEquals("Jemand", Message.parse("x", json("""{"kind":"song","fromName":"","room":""}""")).fromName)
        assertEquals("vor 1 Min.", ago(0, 90_000))
        assertEquals("gestern", ago(0, 1500 * 60_000))
    }

    @Test
    fun rankingLikeOnThePc() {
        val old = Score.parse(json("""{ "name": "Lea", "week": 50, "weekKey": 100, "total": 300 }"""))
        assertEquals(50, old.weekPoints(100))
        assertEquals(0, old.weekPoints(107))
        // 28.12.2026 ist ein Montag
        assertEquals(LocalDate.of(2026, 12, 28).toEpochDay(), weekKey(LocalDate.of(2026, 12, 30)))
        assertEquals(LocalDate.of(2026, 12, 28).toEpochDay(), weekKey(LocalDate.of(2026, 12, 28)))

        val friends = listOf(Friend("l", "Lea"), Friend("m", "Max"), Friend("t", "Tom"))
        val scores = mapOf("ich" to Score("Ich", 50, 100, 50), "l" to old, "m" to Score("Maximilian", 70, 100, 70), "t" to Score("", 90, 93, 90))
        val list = ranking("ich", friends, scores, 100)
        assertEquals(listOf("1 Maximilian 70", "2 Du 50", "2 Lea 50", "4 Tom 0"), list.map { "${it.place} ${it.name} ${it.points}" })
    }
}
