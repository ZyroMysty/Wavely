package app.wavely.android.feature.playlists

import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dieselben Fälle wie in `native/src/playlists.rs` und `shared.rs` */
class PlaylistsTest {
    private fun track(id: String) = Track(Track.YOUTUBE, id, id)
    private fun tracks(vararg ids: String) = ids.map(::track)
    private fun Playlists.ids(id: String = "p") = this[id]!!.items.map { it.track.id }
    private fun Playlists.item(track: String) = this["p"]!!.items.first { it.track.id == track }.id
    private fun Playlists.move(track: String, after: String?) = move("p", item(track), after?.let { item(it) }, 9)
    private fun own(vararg ids: String) = Playlists().create("p", "Test", tracks(*ids), 1)
    private fun shared(me: String, owner: String, mode: String, vararg ids: String) =
        own().edit("p") { it.copy(shared = Shared(owner, listOf(Member(owner, owner), Member(me, me)), mode = mode)) }.signedIn(Member(me, me)).add("p", tracks(*ids), 1)

    @Test
    fun moveAndInsert() {
        var p = own("a", "b", "c", "d")
        p = p.move("a", "c")
        assertEquals(listOf("b", "c", "a", "d"), p.ids())
        p = p.move("d", null)
        assertEquals(listOf("d", "b", "c", "a"), p.ids())
        assertSame(p, p.move("b", "d"))
        assertSame(p, p.move("b", "b"))
        p = p.move("d", "a")
        assertEquals(listOf("b", "c", "a", "d"), p.ids())
        // Doppelte werden übersprungen
        p = p.add("p", tracks("x", "a", "y", "x"), 5, at = 1)
        assertEquals(listOf("b", "x", "y", "c", "a", "d"), p.ids())
        assertSame(p, p.add("p", tracks("a"), 6))
        assertTrue(p.ops.isEmpty())
    }

    @Test
    fun changesAreAlwaysNewer() {
        // Die Uhr geht nach: die Änderung zählt trotzdem als neuer
        val p = Playlists(listOf(Playlist("p", "A", updatedAt = 100))).rename("p", " B ", 5)
        assertEquals("B", p["p"]!!.name)
        assertEquals(101, p["p"]!!.updatedAt)
        assertSame(p, p.rename("p", "  ", 500))
        assertEquals(mapOf("p" to 102L), p.delete("p", 5).deleted)
    }

    @Test
    fun remoteNewestWins() {
        val local = Playlists(listOf(Playlist("a", "A", createdAt = 1, updatedAt = 10), Playlist("b", "B", createdAt = 2, updatedAt = 10), Playlist("c", "C", createdAt = 3, updatedAt = 10)))
        val p = local.applyRemote(
            listOf(
                Playlist("a", "A neu", createdAt = 1, updatedAt = 11) to false,
                Playlist("b", "B alt", createdAt = 2, updatedAt = 9) to false,
                Playlist("c", updatedAt = 11) to true,
                Playlist("d", "D", createdAt = 9, updatedAt = 1) to false,
                Playlist("e", updatedAt = 11) to true,
            ),
        )
        assertEquals(listOf("D", "B", "A neu"), p.list.map { it.name })
        // Hier danach geändert: Löschen anderswo zählt nicht
        assertSame(local, local.applyRemote(listOf(Playlist("a", updatedAt = 9) to true)))
        // Gemeinsame lässt der Abgleich der eigenen in Ruhe
        val s = shared("me", "o", Shared.MODE_ADD)
        assertSame(s, s.applyRemote(listOf(Playlist("p", updatedAt = Long.MAX_VALUE) to true)))
    }

    @Test
    fun deletedOfflineStaysDeleted() {
        val p = own("a").delete("p", 50)
        // Alter Stand in der Cloud: kommt nicht zurück, die Markierung muss noch hin
        assertSame(p, p.applyRemote(listOf(Playlist("p", updatedAt = 40) to false)))
        // Danach anderswo geändert: die Änderung ist neuer
        val back = p.applyRemote(listOf(Playlist("p", "Neu", updatedAt = 60) to false))
        assertEquals("Neu", back["p"]!!.name)
        assertTrue(back.deleted.isEmpty())
        // Schon anderswo gelöscht: nichts mehr zu tun
        assertTrue(p.applyRemote(listOf(Playlist("p", updatedAt = 40) to true)).deleted.isEmpty())
    }

    @Test
    fun rightsInSharedPlaylists() {
        var p = shared("me", "owner", Shared.MODE_ADD, "a", "b")
        p = p.edit("p") { x -> x.copy(items = x.items.mapIndexed { i, item -> if (i == 0) item.copy(addedBy = "owner") else item }) }
        assertFalse(p.canEdit(p["p"]!!) || p.isMine(p["p"]!!))
        assertSame(p, p.move("a", "b"))
        assertSame(p, p.remove("p", p.item("a"), 2))
        assertSame(p, p.rename("p", "Anders", 2))
        assertEquals(listOf("a"), p.remove("p", p.item("b"), 2).ids())
        val edit = shared("me", "owner", Shared.MODE_EDIT, "a", "b", "c")
        assertEquals(listOf("b", "c", "a"), edit.move("a", "c").ids())
        // Abgemeldet: gemeinsame verschwinden, eigene bleiben
        assertEquals(listOf("q"), edit.create("q", "", emptyList(), 1).signedIn(null).list.map { it.id })
    }

    @Test
    fun opsAndPositions() {
        var p = shared("me", "me", Shared.MODE_ADD, "a", "b").add("p", tracks("x"), 1, at = 1)
        assertEquals(listOf(1.0, 1.5, 2.0), p["p"]!!.items.map { it.pos })
        assertTrue(p["p"]!!.items.all { it.addedBy == "me" && it.addedByName == "me" })
        assertEquals(3, p.ops.size)
        // Nur der verschobene Eintrag bekommt eine neue Stelle
        p = p.copy(ops = emptyList()).move("a", "b")
        assertEquals(listOf("x", "b", "a"), p.ids())
        assertEquals(listOf(SharedOp.Pos("p", p.item("a"), 3.0)), p.ops)
        // Gleiche Stellen (zwei haben gleichzeitig ans Ende gehängt): neu durchzählen
        p = p.copy(ops = emptyList()).edit("p") { x -> x.copy(items = x.items.map { it.copy(pos = 5.0) }) }.move("a", "x")
        assertEquals(listOf("x", "a", "b"), p.ids())
        assertEquals(listOf(1.0, 2.0, 3.0), p["p"]!!.items.map { it.pos })
        assertEquals(3, p.ops.size)
    }

    @Test
    fun sameFileAsOnThePc() {
        val dir = Files.createTempDirectory("wavely").toFile()
        val files = JsonFiles(dir)
        val fromPc = """{"version":1,"playlists":[{"id":"p1","name":"Mix","description":"","createdAt":5,"updatedAt":6,"items":[
            {"id":"i1","addedAt":7,"track":{"source":"soundcloud","id":123,"title":"T","artist":null,"album":null,"duration":3.5,"artworkUrl":null}}]},
            {"id":"p2","name":"G","items":[{"id":"i2","addedAt":1,"track":{"source":"youtube","id":"v"},"addedBy":"u","addedByName":"Lea","pos":1.5}],
             "shared":{"owner":"u","members":[{"uid":"u","name":"Lea"}],"invited":[],"mode":"edit","rev":3}}]}"""
        File(dir, "playlists.json").writeText(fromPc)
        val scope = TestScope()
        val store = PlaylistStore(files, scope, Dispatchers.Unconfined)
        assertEquals("123", store.value["p1"]!!.items[0].track.id)
        assertEquals(3L, store.value["p2"]!!.shared!!.rev)
        store.rename("p1", "Neu")
        store.delete("p2")
        scope.testScheduler.advanceUntilIdle()
        val json = AppJson.parseToJsonElement(File(dir, "playlists.json").readText())
        // Leere Zusatzfelder fehlen wie am PC
        assertEquals(setOf("id", "name", "description", "createdAt", "updatedAt", "items"), (json.at("playlists", 0) as Map<*, *>).keys)
        assertEquals(setOf("id", "addedAt", "track"), (json.at("playlists", 0, "items", 0) as Map<*, *>).keys)
        // Löschungen überstehen einen Neustart
        val again = PlaylistStore(files, scope, Dispatchers.Unconfined).value
        assertNull(again["p2"])
        assertEquals("Neu", again["p1"]!!.name)
        assertEquals(setOf("p2"), again.deleted.keys)
    }
}
