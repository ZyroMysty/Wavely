package app.wavely.android.feature.friends

import app.wavely.android.account.Firestore
import app.wavely.android.account.Session
import app.wavely.android.account.Write
import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.str
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mehrere Handys gegen dasselbe nachgestellte Firestore (oder den Emulator mit den echten Regeln) */
class FriendsTest {
    private val fake = if (firestoreUrl == null) FakeFirestore() else null
    private val base = firestoreUrl ?: fake!!.start()
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val run = UUID.randomUUID().toString().take(6)

    @After
    fun stop() {
        scope.cancel()
        main.close()
        fake?.stop()
    }

    private inner class Phone(name: String) {
        val uid = "$name-$run"
        val login = MutableStateFlow<Session?>(Session(uid, "", name, "r", "d"))
        val db = Firestore(OkHttpClient(), { testToken(uid) }, base)
        val settings = SettingsStore(JsonFiles(Files.createTempDirectory("wavely").toFile()))
        val messages = Messages()
        val shown = mutableListOf<String>()
        var playing = NowPlaying(null, false, 0.0)
        var time = System.currentTimeMillis()
        val friends = Friends(login, db, JsonFiles(Files.createTempDirectory("wavely").toFile()), settings, messages, scope, { playing }, now = { time })
        val state get() = friends.state.value

        init {
            scope.launch { messages.messages.collect { shown += it.text } }
        }

        suspend fun expect(text: String) = until("„$text“, aber: $shown") { shown.any { it.contains(text) } }
        suspend fun load() = scope.launch { friends.load() }.join()
        suspend fun activity() = db.get("activity/$uid")
    }

    private suspend fun until(what: String, check: suspend () -> Boolean) = try {
        withTimeout(10_000) { while (!check()) delay(20) }
    } catch (e: Exception) {
        throw AssertionError("Nicht eingetreten: $what", e)
    }

    private suspend fun befriend(a: Phone, b: Phone) {
        a.load()
        b.load()
        a.friends.add(showCode(b.state.code!!).lowercase())
        a.expect("Anfrage an ${b.login.value!!.name} geschickt")
        b.load()
        b.friends.accept(a.uid)
        b.expect("Du bist jetzt mit ${a.login.value!!.name} befreundet")
        a.load()
    }

    @Test
    fun requestAcceptAndRemove() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        lea.load()
        assertNull(lea.state.error)
        val code = lea.state.code
        assertEquals(8, code!!.length)
        // Beim nächsten Start derselbe Code
        assertEquals(code, Phone("Lea").also { it.load() }.state.code)

        lea.friends.add("ABC")
        lea.expect("8 Zeichen")
        lea.friends.add(code)
        lea.expect("dein eigener Code")

        befriend(lea, max)
        assertEquals(listOf(Friend(max.uid, "Max")), lea.state.friends)
        assertEquals(emptyList<Message>(), lea.state.outgoing)
        assertEquals(listOf(Friend(lea.uid, "Lea")), max.state.friends)
        assertEquals(emptyList<Message>(), max.state.inbox)

        max.friends.remove(lea.uid)
        max.expect("nicht mehr in deiner Freundesliste")
        lea.load()
        assertEquals(emptyList<Friend>(), lea.state.friends)
    }

    @Test
    fun bothAskAtTheSameTime() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        lea.load()
        max.load()
        lea.friends.add(max.state.code!!)
        lea.expect("geschickt")
        max.friends.add(lea.state.code!!)
        max.expect("geschickt")
        lea.load()
        // Anfrage der anderen Person liegt schon da: gleich befreundet
        max.load()
        max.friends.add(lea.state.code!!)
        max.expect("jetzt mit Lea befreundet")
        lea.load()
        assertEquals(1, lea.state.friends.size)
        assertEquals(emptyList<Message>(), lea.state.inbox)
        assertEquals(emptyList<Message>(), max.state.outgoing)
    }

    @Test
    fun songsArriveAndSpamIsStopped() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        befriend(lea, max)
        val sent = mutableListOf<SentToFriend>()
        scope.launch { lea.friends.sent.collect { sent += it } }
        delay(50)
        val song = Track("youtube", "v1", "Lied", "Band", duration = 200.0)
        for (i in 1..3) {
            lea.friends.sendTrack(max.uid, song.copy(id = "v$i"))
            until("$i geschickt") { sent.size == i }
        }
        lea.friends.sendTrack(max.uid, song)
        lea.expect("Nicht so schnell – an Max kannst du wieder etwas in")
        assertEquals(3, sent.size)
        assertEquals("v1", sent[0].track!!.id)

        // An der App vorbei geschickt: Der Empfänger wirft es weg
        lea.db.commit(Write.set("inbox/spam-$run", buildJsonObject {
            put("kind", "song")
            put("from", lea.uid)
            put("fromName", "Lea")
            put("to", max.uid)
            put("at", lea.time + 1000)
            put("track", trackJson(song))
        }))
        max.load()
        assertEquals(3, max.state.inbox.size)
        assertTrue(max.state.inbox.all { it.track!!.title == "Lied" })
        max.expect("Lea hat dir einen Song geschickt")
        assertNull(max.db.query("inbox", listOf(app.wavely.android.account.Filter("to", "EQUAL", kotlinx.serialization.json.JsonPrimitive(max.uid)))).firstOrNull { it.id == "spam-$run" })

        max.friends.forget(max.state.inbox[0].id)
        until("entfernt") { max.load(); max.state.inbox.size == 2 }
    }

    @Test
    fun activityOnlyForFriendsAndOnlyIfWanted() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        befriend(lea, max)
        lea.playing = NowPlaying(Track("youtube", "v1", "Lied", duration = 200.0), true, 12.0)
        lea.friends.hostedRoom = { "ABC234" }
        lea.friends.setShare(true)
        until("Aktivität") { lea.activity().str("track", "title") == "Lied" }
        val watching = scope.launch { max.friends.watch() }
        until("Max sieht den Song") { max.state.activity[lea.uid]?.track?.title == "Lied" }
        assertEquals("Hört gerade: Lied · Zusammen hören offen", statusText(max.state.activity[lea.uid], lea.time))
        watching.cancel()

        lea.friends.setShare(false)
        until("ohne Song") { lea.activity().let { it != null && it.str("track") == null && it.str("room") == null } }
        lea.friends.setInvisible(true)
        until("unsichtbar") { lea.activity() == null }
        lea.friends.setInvisible(false)
        until("wieder da") { lea.activity() != null }
    }

    @Test
    fun loggingOutGoesOffline() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        befriend(lea, max)
        lea.friends.start()
        until("online") { lea.activity() != null }
        lea.login.value = null
        until("offline") { lea.activity() == null }
        assertEquals(FriendsState(), lea.state)
    }

    @Test
    fun blocking() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        befriend(lea, max)
        lea.friends.sendTrack(max.uid, Track("youtube", "v", "Lied"))
        lea.expect("geschickt")
        max.load()
        max.friends.block(lea.uid)
        max.expect("Lea ist blockiert")
        max.load()
        assertEquals(emptyList<Friend>(), max.state.friends)
        assertEquals(emptyList<Message>(), max.state.inbox)
        assertEquals(listOf(Friend(lea.uid, "Lea")), max.state.blocked)
        lea.load()
        assertEquals(emptyList<Friend>(), lea.state.friends)
        if (firestoreUrl != null) {
            lea.friends.add(max.state.code!!)
            lea.expect("Die Anfrage wurde nicht angenommen.")
        }
        max.friends.add(lea.state.code!!)
        max.expect("Du hast Lea blockiert")
        max.friends.unblock(lea.uid)
        max.expect("aufgehoben")
        max.load()
        assertEquals(emptyList<Friend>(), max.state.blocked)
    }

    @Test
    fun scoresForTheRanking() = runBlocking {
        val lea = Phone("Lea")
        val max = Phone("Max")
        befriend(lea, max)
        max.db.commit(Write.set("scores/${max.uid}", buildJsonObject {
            put("name", "Max")
            put("week", 40)
            put("weekKey", weekKey())
            put("month", 40)
            put("monthKey", 202612)
            put("total", 40)
            put("at", max.time)
        }))
        val watching = scope.launch { lea.friends.watch() }
        until("Punkte") { lea.state.scores.isNotEmpty() }
        watching.cancel()
        assertEquals(listOf("Max 40", "Du 0"), ranking(lea.uid, lea.state.friends, lea.state.scores, weekKey()).map { "${it.name} ${it.points}" })
        assertNotNull(lea.state.scores[max.uid])
    }
}
