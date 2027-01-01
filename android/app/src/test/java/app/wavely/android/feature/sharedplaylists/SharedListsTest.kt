package app.wavely.android.feature.sharedplaylists

import app.wavely.android.account.FakeFirestore
import app.wavely.android.account.Firestore
import app.wavely.android.account.Write
import app.wavely.android.core.fetch
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import app.wavely.android.feature.friends.forFriend
import app.wavely.android.feature.playlists.Member
import app.wavely.android.feature.playlists.PlaylistStore
import app.wavely.android.feature.playlists.PlaylistSync
import app.wavely.android.feature.playlists.Shared
import app.wavely.android.feature.playlists.SharedOp
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Mehrere Leute mit je eigenem Gerät an einer Cloud */
abstract class SharedScenarios {
    @get:Rule
    val folder = TemporaryFolder()

    abstract fun client(uid: String): Firestore

    /** Ohne Regeln, zum Vorbereiten und Nachsehen */
    abstract val admin: Firestore

    inner class Person(name: String) {
        val me = Member(name.lowercase(), name)
        val db = client(me.uid)
        val notices = mutableListOf<String>()
        val store = PlaylistStore(JsonFiles(folder.newFolder()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined).also { s -> s.apply { it.signedIn(me) } }
        val friends = CloudFriends(db)
        val lists = SharedLists(store, db, { friends }, { me }, { notices += it })

        fun titles(id: String) = store.value[id]?.items?.map { it.track.title }
        fun item(id: String, title: String) = store.value[id]!!.items.first { it.track.title == title }.id
        suspend fun ownSync() = PlaylistSync(store, db).sync(me.uid)
    }

    val alice by lazy { Person("Alice") }
    val bob by lazy { Person("Bob") }

    fun track(id: String) = Track(Track.YOUTUBE, id, id)

    suspend fun befriend(a: Person, b: Person) = admin.commit(
        Write.set(
            "friendships/${a.me.uid}_${b.me.uid}",
            buildJsonObject {
                put("members", JsonArray(listOf(JsonPrimitive(a.me.uid), JsonPrimitive(b.me.uid))))
                put("names", JsonObject(listOf(a, b).associate { it.me.uid to JsonPrimitive(it.me.name) }))
                put("since", 1)
            },
        ),
    )

    /** Alice hat eine Playlist mit a und b, Bob ist dabei */
    suspend fun shareWithBob(): String {
        befriend(alice, bob)
        alice.friends.refresh(alice.me.uid)
        assertEquals(listOf(bob.me), alice.friends.friends.value)
        val id = alice.store.create("Mix", listOf(track("a"), track("b")))
        alice.ownSync()
        assertEquals("Bob zu „Mix“ eingeladen", alice.lists.invite(id, bob.me))
        bob.friends.refresh(bob.me.uid)
        bob.lists.accept(bob.friends.invitations.value.single())
        alice.lists.sync()
        return id
    }

    @Test
    fun inviteAddAndEdit() = runBlocking {
        val id = shareWithBob()
        assertEquals(listOf("a", "b"), bob.titles(id))
        assertEquals(listOf("Alice", "Bob"), alice.store.value[id]!!.shared!!.members.map { it.name })
        assertTrue(alice.store.value[id]!!.shared!!.invited.isEmpty())
        bob.friends.refresh(bob.me.uid)
        assertTrue(bob.friends.invitations.value.isEmpty())

        // Unter den eigenen Playlists steht sie jetzt als gelöscht, hier bleibt sie
        alice.ownSync()
        assertEquals("true", admin.get("users/alice/playlists/$id").str("deleted"))
        assertNotNull(alice.store.value[id]?.shared)

        bob.store.add(id, listOf(track("c")))
        assertFalse(bob.store.move(id, bob.item(id, "c"), null))
        assertFalse(bob.store.remove(id, bob.item(id, "a")))
        bob.lists.sync()
        assertTrue(bob.store.value.ops.isEmpty())
        alice.lists.sync()
        assertEquals(listOf("a", "b", "c"), alice.titles(id))
        assertEquals("Bob", alice.store.value[id]!!.items.last().addedByName)

        alice.lists.setMode(id, Shared.MODE_EDIT)
        alice.store.rename(id, "Sommer")
        alice.lists.sync()
        bob.lists.sync()
        assertEquals("Sommer", bob.store.value[id]!!.name)
        assertTrue(bob.store.move(id, bob.item(id, "c"), null))
        assertTrue(bob.store.remove(id, bob.item(id, "a")))
        bob.lists.sync()
        alice.lists.sync()
        assertEquals(listOf("c", "b"), alice.titles(id))
        assertTrue(alice.notices.isEmpty() && bob.notices.isEmpty())
    }

    @Test
    fun bothAddAtTheSameTime() = runBlocking {
        val id = shareWithBob()
        alice.store.add(id, listOf(track("x")))
        bob.store.add(id, listOf(track("y")))
        bob.lists.sync()
        alice.lists.sync()
        bob.lists.sync()
        assertEquals(setOf("a", "b", "x", "y"), alice.titles(id)!!.toSet())
        assertEquals(alice.titles(id), bob.titles(id))
    }

    @Test
    fun movingRemovedSongReloads() = runBlocking {
        val id = shareWithBob()
        alice.lists.setMode(id, Shared.MODE_EDIT)
        bob.lists.sync()
        alice.store.remove(id, alice.item(id, "b"))
        alice.lists.sync()
        bob.store.move(id, bob.item(id, "b"), null)
        bob.store.add(id, listOf(track("c")))
        bob.lists.sync()
        // Das Verschieben ging ins Leere, der neue Song ist trotzdem da
        assertEquals(1, bob.notices.size)
        assertEquals(listOf("a", "c"), bob.titles(id))
        assertTrue(bob.store.value.ops.isEmpty())
    }

    @Test
    fun leaveAndRemove() = runBlocking {
        val id = shareWithBob()
        bob.lists.leave(id)
        assertNull(bob.store.value[id])
        bob.lists.sync()
        assertNull(bob.store.value[id])
        alice.lists.sync()
        assertEquals(listOf(alice.me), alice.store.value[id]!!.shared!!.members)

        alice.lists.invite(id, bob.me)
        bob.friends.refresh("bob")
        bob.lists.accept(bob.friends.invitations.value.single())
        assertEquals(listOf("a", "b"), bob.titles(id))
        alice.lists.removeMember(id, bob.me)
        bob.lists.sync()
        assertNull(bob.store.value[id])
        assertEquals(listOf("„Mix“ wird nicht mehr mit dir geteilt"), bob.notices)

        alice.lists.invite(id, bob.me)
        bob.friends.refresh("bob")
        bob.lists.decline(bob.friends.invitations.value.single())
        alice.lists.sync()
        assertTrue(alice.store.value[id]!!.shared!!.invited.isEmpty())
    }

    @Test
    fun endKeepsAllSongs() = runBlocking {
        val id = shareWithBob()
        // Alice weiß davon noch nichts
        bob.store.add(id, listOf(track("c")))
        bob.lists.sync()
        alice.lists.end(id, delete = false)
        val p = alice.store.value[id]!!
        assertNull(p.shared)
        assertEquals(listOf("a", "b", "c"), alice.titles(id))
        assertTrue(p.items.all { it.addedBy.isEmpty() })
        assertNull(admin.get("sharedPlaylists/$id"))
        assertTrue(admin.list("sharedPlaylists/$id/items").isEmpty())
        // … und liegt wieder bei den eigenen
        alice.ownSync()
        assertEquals("false", admin.get("users/alice/playlists/$id").str("deleted"))
        assertNotNull(alice.store.value[id])
        bob.lists.sync()
        assertNull(bob.store.value[id])
    }

    @Test
    fun interruptedEndKeepsAllSongs() = runBlocking {
        val id = shareWithBob()
        // Beim Löschen in der Cloud war das Internet weg: ein Teil der Songs fehlt dort schon
        alice.db.commit(SharedCloud.unshare(id, alice.me.uid))
        alice.db.commit(Write.delete("sharedPlaylists/$id/items/${alice.item(id, "a")}"))
        bob.lists.sync()
        assertNull(bob.store.value[id])
        alice.lists.sync()
        assertNull(alice.store.value[id]!!.shared)
        assertEquals(listOf("a", "b"), alice.titles(id))
        // … und noch einmal teilen räumt die Reste weg
        alice.lists.invite(id, bob.me)
        assertEquals(2, admin.list("sharedPlaylists/$id/items").size)
        assertEquals(listOf("a", "b"), alice.titles(id))
    }

    @Test
    fun deleteForEveryone() = runBlocking {
        val id = shareWithBob()
        alice.lists.end(id, delete = true)
        alice.ownSync()
        assertNull(alice.store.value[id])
        assertEquals("true", admin.get("users/alice/playlists/$id").str("deleted"))
        assertNull(admin.get("sharedPlaylists/$id"))
    }

    @Test
    fun halfSharedPlaylistIsRepaired() = runBlocking {
        befriend(alice, bob)
        val id = alice.store.create("Mix", listOf(track("a"), track("b")))
        // Beim Hochladen der Songs war das Internet weg, auch zum Aufräumen
        alice.db.commit(SharedCloud.create(id, "Mix", Shared(alice.me.uid, listOf(alice.me), listOf(bob.me), rev = SharedCloud.NOT_READY), 1))
        alice.lists.sync()
        assertNull(alice.store.value[id]!!.shared)
        assertEquals(listOf("a", "b"), alice.titles(id))
        alice.lists.invite(id, bob.me)
        assertEquals(2, admin.list("sharedPlaylists/$id/items").size)
        assertEquals("0", admin.get("sharedPlaylists/$id").str("rev"))
    }
}

class SharedListsTest : SharedScenarios() {
    private val cloud = FakeFirestore()
    override fun client(uid: String) = cloud.client()
    override val admin by lazy { cloud.client() }

    @After
    fun stop() = cloud.close()

    @Test
    fun keepsChangesWithoutInternet() = runBlocking {
        val id = shareWithBob()
        cloud.failWith = 503
        bob.store.add(id, listOf(track("c")))
        assertThrows(Exception::class.java) { runBlocking { bob.lists.sync() } }
        assertEquals(1, bob.store.value.ops.size)
        cloud.failWith = null
        bob.lists.sync()
        alice.lists.sync()
        assertEquals(listOf("a", "b", "c"), alice.titles(id))
    }

    @Test
    fun lostAnswers() = runBlocking {
        val id = shareWithBob()
        cloud.loseAnswer = true
        bob.store.add(id, listOf(track("c")))
        assertThrows(Exception::class.java) { runBlocking { bob.lists.sync() } }
        bob.store.add(id, listOf(track("d")))
        bob.lists.sync()
        assertTrue(bob.notices.isEmpty())
        assertEquals(listOf("a", "b", "c", "d"), bob.titles(id))
        alice.lists.sync()
        assertEquals(bob.titles(id), alice.titles(id))

        // Beim Teilen: der zweite Versuch räumt den ersten weg
        val second = alice.store.create("Zwei", listOf(track("x")))
        cloud.loseAnswer = true
        assertThrows(Exception::class.java) { runBlocking { alice.lists.invite(second, bob.me) } }
        alice.lists.sync()
        assertEquals(listOf("x"), alice.titles(second))
        alice.lists.invite(second, bob.me)
        assertEquals(1, cloud.docs.keys.count { it.startsWith("sharedPlaylists/$second/items/") })
    }

    @Test
    fun localPathsStayPrivate() = runBlocking {
        val id = shareWithBob()
        val song = Track(Track.LOCAL, "C:\\Musik\\a.mp3", "Eigener", path = "C:\\Musik\\a.mp3")
        alice.store.add(id, listOf(song))
        alice.lists.sync()
        assertFalse(cloud.docs.filterKeys { it.startsWith("sharedPlaylists") }.toString().contains("Musik"))
        alice.lists.sync(force = id)
        assertEquals(song, alice.store.value[id]!!.items.last().track)
        // Gleiche Prüfsumme wie am PC (`fnv_hash`)
        assertEquals("local-1gy80ak", forFriend(song).id)
    }

    @Test
    fun texts() {
        assertEquals("Lea", namesText(listOf("Lea")))
        assertEquals("Lea, Max und Tom", namesText(listOf("Lea", "Max", "Tom")))
    }
}

/**
 * Dieselben Abläufe gegen den Firestore-Emulator mit den echten Regeln (`firebase/firestore.rules`).
 * Läuft nur mit `WAVELY_FIRESTORE_EMULATOR=127.0.0.1:PORT`; Anleitung in `android/README.md`.
 */
class SharedRulesTest : SharedScenarios() {
    private val host = System.getenv("WAVELY_FIRESTORE_EMULATOR").orEmpty()
    private val http = OkHttpClient()

    private fun client(token: String, @Suppress("UNUSED_PARAMETER") raw: Unit) = Firestore(http, { token }, "http://$host/v1")

    override fun client(uid: String): Firestore {
        fun part(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val now = System.currentTimeMillis() / 1000
        val project = Firestore.PROJECT
        val body = """{"iss":"https://securetoken.google.com/$project","aud":"$project","sub":"$uid","user_id":"$uid","iat":$now,"exp":${now + 3600},"auth_time":$now,"firebase":{"sign_in_provider":"password","identities":{}}}"""
        return client("${part("""{"alg":"none","typ":"JWT"}""")}.${part(body)}.", Unit)
    }

    override val admin by lazy { client("owner", Unit) }

    @Before
    fun start() = runBlocking {
        assumeTrue(host.startsWith("127.0.0.1:"))
        val rules = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "firebase/firestore.rules") }.first { it.exists() }.readText()
        val body = buildJsonObject {
            putJsonObject("rules") { putJsonArray("files") { addJsonObject { put("name", "firestore.rules"); put("content", rules) } } }
        }
        val base = "http://$host/emulator/v1/projects/${Firestore.PROJECT}"
        val set = http.fetch(Request.Builder().url("$base:securityRules").put(body.toString().toRequestBody()).build())
        assertTrue(set.body, set.ok)
        assertTrue(http.fetch(Request.Builder().url("$base/databases/(default)/documents").delete().build()).ok)
    }

    /** Wer beim Beenden offline war, darf die Playlist danach nicht wieder aufwecken */
    @Test
    fun lateChangesDoNotReviveEndedPlaylist() = runBlocking {
        val id = shareWithBob()
        alice.db.commit(SharedCloud.unshare(id, alice.me.uid))
        bob.store.add(id, listOf(track("c")))
        bob.lists.sync()
        assertNull(bob.store.value[id])
        assertEquals("-1", admin.get("sharedPlaylists/$id").str("rev"))
    }

    @Test
    fun rightsAreEnforced() = runBlocking {
        val id = shareWithBob()
        alice.lists.setMode(id, Shared.MODE_EDIT)
        bob.lists.sync()
        alice.lists.setMode(id, Shared.MODE_ADD)
        // Bob weiß noch nicht, dass er nichts mehr verschieben darf
        bob.store.move(id, bob.item(id, "b"), null)
        bob.lists.sync()
        assertEquals(1, bob.notices.size)
        assertEquals(listOf("a", "b"), bob.titles(id))
        assertEquals(emptyList<SharedOp>(), bob.store.value.ops)
        // Ohne Einladung kommt niemand hinein
        val carol = Person("Carol")
        val e = assertThrows(SharedException::class.java) { runBlocking { carol.lists.accept(Invitation("x", "Alice", id, "Mix")) } }
        assertEquals("Die Einladung zu „Mix“ gilt nicht mehr.", e.message)
    }
}
