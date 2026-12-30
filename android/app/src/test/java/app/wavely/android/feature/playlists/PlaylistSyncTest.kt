package app.wavely.android.feature.playlists

import app.wavely.android.account.FakeFirestore
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Zwei Geräte eines Kontos gegen einen nachgestellten Server */
class PlaylistSyncTest {
    private val cloud = FakeFirestore()
    private var clock = 1000L

    private inner class Phone {
        val store = PlaylistStore(JsonFiles(Files.createTempDirectory("wavely").toFile()), TestScope(), Dispatchers.Unconfined) { clock++ }
        val sync = PlaylistSync(store, cloud.client())
        fun sync() = runBlocking { sync.sync("u") }
        fun names() = store.value.list.map { it.name }
    }

    private val a = Phone()
    private val b = Phone()
    private val song = Track(Track.LOCAL, "C:\\a.mp3", "A", path = "C:\\a.mp3")

    @After
    fun stop() = cloud.close()

    @Test
    fun travelsBetweenDevices() {
        val id = a.store.create("Mix", listOf(song))
        a.sync()
        val doc = cloud.docs["users/u/playlists/$id"]!!
        // Wie am PC: ohne ID, mit „deleted“, ohne Pfad der Datei
        assertEquals(setOf("name", "description", "createdAt", "updatedAt", "items", "deleted"), doc.keys)
        assertNull(doc.str("items", 0, "track", "path"))
        b.sync()
        assertEquals(listOf("Mix"), b.names())

        // Nichts geändert: nichts schreiben
        val before = cloud.commits
        a.sync()
        b.sync()
        assertEquals(before, cloud.commits)

        b.store.rename(id, "Neu")
        b.sync()
        a.sync()
        assertEquals(listOf("Neu"), a.names())
        a.store.delete(id)
        a.sync()
        b.sync()
        assertTrue(b.names().isEmpty() && a.store.value.deleted.isEmpty())
        assertEquals("true", cloud.docs["users/u/playlists/$id"].str("deleted"))
    }

    @Test
    fun catchesUpAfterBeingOffline() {
        val (one, two) = a.store.create("Eins", listOf(song)) to a.store.create("Zwei", listOf(song))
        a.sync()
        b.sync()
        cloud.failWith = 503
        a.store.delete(one)
        a.store.rename(two, "Zwei alt")
        assertTrue(runCatching { a.sync() }.isFailure)
        cloud.failWith = null
        // Das andere Gerät ändert später: seine Änderung gewinnt, auch gegen das Löschen
        b.store.rename(one, "Eins neu")
        b.store.rename(two, "Zwei neu")
        b.sync()
        val three = a.store.create("Drei", emptyList())
        a.sync()
        b.sync()
        assertEquals(setOf("Eins neu", "Zwei neu", "Drei"), a.names().toSet())
        assertEquals(a.store.value.list, b.store.value.list)
        assertEquals(three, b.store.value.list.first { it.name == "Drei" }.id)
    }

    @Test
    fun oneBadPlaylistDoesNotStopTheRest() {
        cloud.docs["users/u/playlists/x"] = AppJson.parseToJsonElement("""{"name":"Kaputt","items":"?"}""") as JsonObject
        val big = a.store.create("Zu groß", emptyList())
        a.store.create("Geht", emptyList())
        cloud.refuse = { it.endsWith(big) }
        a.sync()
        assertEquals("Kaputt", cloud.docs["users/u/playlists/x"].str("name"))
        assertEquals(listOf("Geht", "Kaputt"), cloud.docs.values.mapNotNull { it.str("name") }.sorted())
        cloud.refuse = { false }
        a.sync()
        assertEquals("Zu groß", cloud.docs["users/u/playlists/$big"].str("name"))
    }
}
