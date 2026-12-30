package app.wavely.android.feature.together

import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import app.wavely.android.feature.friends.num
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Beispiele aus `native/src/together.rs` und `rtdb.rs`: Handy und PC müssen gleich rechnen */
class ProtocolTest {
    private fun json(text: String) = AppJson.parseToJsonElement(text)

    // --- Zusammen hören --------------------------------------------------------------------

    @Test
    fun peopleList() {
        val clock = RoomClock({ 1_000_000 }, 0)
        val members = listOf(
            Member("a", "Max", Mode.REMOTE, 1_000_000), Member("me", "Sarah", Mode.LISTEN, 1_000_000),
            Member("old", "Weg", Mode.LISTEN, 1_000_000 - MEMBER_TIMEOUT_MS - 1),
        )
        assertEquals(
            listOf("Hanna · Gastgeber", "Max · Fernbedienung", "Sarah (du) · hört mit"),
            people(Room("ABC234", false, "me", "Hanna", clock, members = members)).map { it.text },
        )
        assertEquals(listOf("Hanna (du) · Gastgeber", "Noch niemand dabei"), people(Room("ABC234", true, "h", "Hanna", clock)).map { it.text })
    }

    private fun state(playing: Boolean, position: Double, at: Long, loading: Boolean = false) = HostState.parse(
        json("""{"track":{"source":"youtube","id":"x","duration":200.0},"key":"youtube:x","index":0,"playing":$playing,"loading":$loading,"position":$position,"at":$at,"seq":1}"""),
    )!!

    @Test
    fun expectedRunsOnlyWhilePlaying() {
        assertEquals(12.5, state(true, 10.0, 1_000).expected(3_500), 0.0)
        assertEquals(10.0, state(false, 10.0, 1_000).expected(3_500), 0.0)
        assertEquals(10.0, state(true, 10.0, 5_000).expected(3_500), 0.0)
        assertEquals(200.0, state(true, 199.0, 0).expected(10_000), 0.0)
        assertEquals(3.0, state(true, 3.0, 0, loading = true).expected(5_000), 0.0)
    }

    @Test
    fun correctionSoftThenSeek() {
        fun rate(diff: Double) = (correction(diff) as Correction.Rate).rate
        assertEquals(1f, rate(0.01))
        assertTrue(rate(0.2) in 0.9501f..0.9999f)
        assertTrue(rate(-0.2) in 1.0001f..1.0499f)
        assertEquals(0.95f, rate(0.9), 1e-6f)
        assertEquals(Correction.Seek, correction(1.2))
        assertEquals(Correction.Seek, correction(-1.2))
    }

    private val song = Track(Track.YOUTUBE, "b", "B")
    private val all = listOf(
        Cmd.Play to """{"type":"play"}""",
        Cmd.Pause to """{"type":"pause"}""",
        Cmd.Seek(12.5) to """{"type":"seek","position":12.5}""",
        Cmd.Next to """{"type":"next"}""",
        Cmd.Prev to """{"type":"prev"}""",
        Cmd.Jump(3, "youtube:a") to """{"type":"jump","index":3,"key":"youtube:a"}""",
        Cmd.Add(listOf(song), true) to """{"type":"add","tracks":[{"source":"youtube","id":"b","title":"B","artist":null,"album":null,"duration":0.0,"artworkUrl":null}],"next":true}""",
        Cmd.Move(1, 4, "youtube:c") to """{"type":"move","from":1,"to":4,"key":"youtube:c"}""",
        Cmd.Remove(2, "youtube:d") to """{"type":"remove","index":2,"key":"youtube:d"}""",
        Cmd.Clear to """{"type":"clear"}""",
    )

    @Test
    fun commandsAndRights() {
        for ((cmd, text) in all) {
            assertEquals(json(text), cmd.toJson())
            assertEquals(cmd, Cmd.parse(cmd.toJson()))
        }
        fun allowed(p: Perms) = all.map { it.first }.filter { it.allowed(p) }
        assertTrue(allowed(Perms(add = false)).isEmpty())
        assertTrue(allowed(Perms()).all { it is Cmd.Add })
        assertEquals(6, allowed(Perms(add = false, control = true)).size)
        assertEquals(3, allowed(Perms(add = false, order = true)).size)
    }

    @Test
    fun badCommandsRejected() {
        listOf(
            """{"type":"explode"}""", """{"type":"seek","position":-3}""", """{"type":"seek"}""", """{"type":"add","tracks":[]}""",
            """{"type":"add","tracks":[{"title":"ohne id"}]}""", """{"type":"jump"}""", """{"type":"remove","index":-1}""",
        ).forEach { assertNull(it, Cmd.parse(json(it))) }
        val add = Cmd.parse(json("""{"type":"add","tracks":{"0":{"source":"youtube","id":"z"}}}""")) as Cmd.Add
        assertEquals(1, add.tracks.size)
        assertFalse(add.next)
    }

    @Test
    fun permsDefaults() {
        assertEquals(Perms(add = true, control = false, order = false), Perms.parse(null))
        val p = Perms(add = false, control = true, order = true)
        assertEquals(p, Perms.parse(p.toJson()))
        assertEquals(json("""{"add":false,"control":true,"order":true}"""), p.toJson())
    }

    @Test
    fun resolveByKey() {
        val keys = listOf("a", "b", "c", "b")
        assertEquals(1, resolve(keys, 1, "b"))
        assertEquals(1, resolve(keys, 2, "b"))
        assertEquals(2, resolve(keys, 0, "c"))
        assertNull(resolve(keys, 0, "zzz"))
        assertEquals(3, resolve(keys, 3, ""))
        assertNull(resolve(keys, 9, ""))
    }

    @Test
    fun windowAroundCurrent() {
        assertEquals(0 until 10, queueWindow(10, 3))
        assertEquals(480 until 680, queueWindow(1000, 500))
        assertEquals(0 until 0, queueWindow(0, -1))
        assertEquals(9 until 30, queueWindow(30, 29))
        val tracks = List(30) { Track(Track.YOUTUBE, "s$it") }
        val q = queueJson(tracks, 29)
        assertEquals(9.0, q.num("start"))
        assertEquals("s9", q.str("items", 0, "id"))
    }

    @Test
    fun publishOnlyOnRealChanges() {
        val track = Track(Track.YOUTUBE, "x", duration = 200.0)
        val published = HostState(track, 0, playing = true, position = 10.0, at = 1_000, seq = 1)
        val later = published.copy(position = 12.0)
        assertFalse(published.outdated(later, 3_000))
        assertTrue(published.outdated(published.copy(position = 11.5), 3_000))
        assertTrue(published.outdated(later.copy(playing = false), 3_000))
        assertTrue(published.outdated(later.copy(track = track.copy(id = "y")), 3_000))
        val loading = published.copy(loading = true, position = 0.0)
        assertTrue(published.outdated(loading, 3_000))
        assertFalse(loading.copy(at = 3_000).outdated(loading, 9_000))
        assertEquals("false", loading.toJson().str("playing"))
    }

    @Test
    fun stateFormat() {
        val state = HostState(Track(Track.YOUTUBE, "x", "Titel", "Wer", duration = 200.0), 2, true, false, 1.5, 1234, 7)
        val v = state.toJson()
        assertEquals(setOf("track", "key", "index", "playing", "loading", "position", "at", "seq"), v.keys)
        assertEquals("youtube:x", v.str("key"))
        assertEquals(state, HostState.parse(v))
        // Eigene Dateien: Pfad und ID bleiben privat
        val local = queueJson(listOf(Track(Track.LOCAL, "/storage/Musik/geheim.mp3", "T", path = "/storage/Musik/geheim.mp3")), 0)
        assertFalse(local.toString(), "geheim" in local.toString())
        val empty = HostState().toJson()
        assertEquals(JsonNull, empty.at("track"))
        assertEquals("", empty.str("key"))
        // Leere Felder speichert die Datenbank nicht
        assertEquals(HostState(), HostState.parse(json("""{"key":"","playing":false,"loading":false,"position":0,"at":0,"seq":0}""")))
    }

    @Test
    fun commandsFromStreamEvents() {
        fun ids(e: StreamEvent) = collectCommands(e).map { "${it.uid}/${it.id}" }
        assertEquals(listOf("u1/k1", "u1/k2", "u2/k3"), ids(StreamEvent.Put("/", json("""{"u1":{"k1":{"type":"play"},"k2":{"type":"next"}},"u2":{"k3":{"type":"pause"}}}"""))))
        assertEquals(listOf("u1/k9"), ids(StreamEvent.Put("/u1/k9", json("""{"type":"seek","position":3}"""))))
        assertEquals(emptyList<String>(), ids(StreamEvent.Put("/u1/k9", JsonNull)))
        assertEquals(listOf("u2/k4"), ids(StreamEvent.Put("/u2", json("""{"k4":{"type":"clear"}}"""))))
        assertEquals(listOf("u3/k5"), ids(StreamEvent.Patch("/", json("""{"u3/k5":{"type":"prev"}}"""))))
        assertEquals(emptyList<String>(), ids(StreamEvent.Patch("/u3/k5", json("""{"position":3}"""))))
    }

    @Test
    fun codesAndModes() {
        assertEquals("ABC12X", roomCode(" ab-c 12x "))
        assertEquals("ABC234", roomCode("wavely://join/ABC234"))
        assertEquals(Mode.REMOTE, Mode.parse("remote"))
        assertEquals(Mode.LISTEN, Mode.parse("irgendwas"))
    }

    // --- Realtime Database --------------------------------------------------------------------

    @Test
    fun serverSentEvents() {
        val p = SseParser()
        assertNull(p.line("event: put"))
        assertNull(p.line("""data: {"path":"/","data":{"a":1}}"""))
        val (event, data) = p.line("")!!
        assertEquals(StreamEvent.Put("/", json("""{"a":1}""")), StreamEvent.parse(event, data))
        p.line("event: keep-alive")
        p.line("data: null")
        assertEquals("keep-alive" to "null", p.line(""))
        assertNull(StreamEvent.parse("keep-alive", "null"))
        assertNull(p.line(""))
        assertEquals(StreamEvent.Denied("Permission denied"), StreamEvent.parse("cancel", "\"Permission denied\""))
        assertEquals(StreamEvent.Lost, StreamEvent.parse("auth_revoked", "\"token expired\""))
    }

    @Test
    fun applyPutPatchDelete() {
        var t: JsonElement = JsonNull
        t = t.apply(StreamEvent.Put("/", json("""{"state":{"playing":true},"members":{"u1":{"name":"A"}}}""")))
        t = t.apply(StreamEvent.Put("/members/u2", json("""{"name":"B"}""")))
        t = t.apply(StreamEvent.Patch("/state", json("""{"playing":false,"position":3}""")))
        assertEquals(json("""{"playing":false,"position":3}"""), t.at("state"))
        t = t.apply(StreamEvent.Put("/members/u1", JsonNull))
        assertEquals(json("""{"u2":{"name":"B"}}"""), t.at("members"))
        t = t.apply(StreamEvent.Put("/members/u2", JsonNull))
        assertNull("leere Knoten verschwinden", t.at("members"))
        t = t.apply(StreamEvent.Put("/commands/x/y", JsonNull))
        assertNull(t.at("commands"))
        assertEquals(JsonNull, t.apply(StreamEvent.Put("/", JsonNull)))
    }

    @Test
    fun applyIntoArrayAndList() {
        fun texts(v: JsonElement?) = v.asList().map { (it as JsonPrimitive).content }
        assertEquals(listOf("a", "b", "c"), texts(json("""{"queue":["a","b"]}""").apply(StreamEvent.Put("/queue/2", JsonPrimitive("c"))).at("queue")))
        assertEquals(listOf("a", "c", "k"), texts(json("""{"q":{"10":"k","2":"c"}}""").apply(StreamEvent.Patch("/", json("""{"q/0":"a"}"""))).at("q")))
        assertEquals(emptyList<String>(), texts(JsonArray(listOf(JsonNull))))
        assertEquals(emptyList<String>(), texts(JsonObject(emptyMap())))
    }

    @Test
    fun clockOffset() {
        assertEquals(1000, Rtdb.offsetFrom(10_000, 10_100, 11_050))
        assertEquals(990L, Rtdb.bestOffset(listOf(300L to 1200L, 40L to 990L, 120L to 1050L)))
        assertNull(Rtdb.bestOffset(emptyList()))
    }
}
