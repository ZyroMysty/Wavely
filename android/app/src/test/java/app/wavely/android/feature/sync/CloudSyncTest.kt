package app.wavely.android.feature.sync

import app.wavely.android.account.Account
import app.wavely.android.core.Cause
import app.wavely.android.core.Messages
import app.wavely.android.core.at
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.History
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.Play
import app.wavely.android.core.store.PlayLog
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.core.store.fnvHash
import app.wavely.android.core.str
import app.wavely.android.feature.points.Points
import app.wavely.android.feature.strings
import app.wavely.android.player.PlayQueue
import app.wavely.android.player.PlayerEvent
import app.wavely.android.player.Repeat
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mehrere Geräte gegen einen nachgestellten Server, nie gegen das echte Firebase */
class CloudSyncTest {
    private val cloud = FakeFirestore()

    /** Mittwoch, damit „vorhin“ in derselben Woche liegt */
    private var now = 1_796_817_600_000L

    @After
    fun stop() = cloud.stop()

    private inner class Device(private val dir: java.io.File = Files.createTempDirectory("wavely").toFile()) {
        val files = JsonFiles(dir)
        private val io = Dispatchers.IO
        private val http = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
        val account = Account(files, http, "${cloud.url}/id", "${cloud.url}/token", "${cloud.url}/fs")
        val settings = SettingsStore(files)
        val plays = PlayLog(files)
        val history = History(files, CoroutineScope(io), io)
        val points = Points(files, plays, settings, Messages(), { account.session.value }, CoroutineScope(io), io) { now }
        val sync = CloudSync(files, account, settings, plays, history, points, io) { now }

        fun login(name: String = "mia") = apply { runBlocking { account.login("$name@example.com", "x") } }
        fun sync(force: Boolean = true) = apply { runBlocking { sync.run(force) } }
        fun ok(force: Boolean = true) = apply { sync(force); assertNull(sync.status.value.problem) }
        fun restart() = Device(dir)

        /** Ganz gehört: zählt für Statistik und Punkte */
        fun hear(id: String, source: String = "youtube", artist: String = "Band $id") {
            now += 200_000
            val track = Track(source = source, id = id, title = "Lied $id", artist = artist, duration = 180.0)
            points.handle(PlayerEvent.Progress(track, now, 100.0, 180.0, 100.0))
            runBlocking { points.unsynced() }
            plays.add(Play.of(track, now, 180.0)!!)
        }

        fun total() = runBlocking { points.summary().total }
        fun ids() = plays.load().map { it.id }
    }

    private fun obj(vararg pairs: Pair<String, Any>) = JsonObject(
        pairs.associate { (k, v) ->
            k to when (v) {
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                is kotlinx.serialization.json.JsonElement -> v
                else -> JsonPrimitive("$v")
            }
        },
    )

    /** So schreibt der PC (`upload_plays` in `native/src/account.rs`) */
    private fun pcPlay(t: Long, id: String, title: String = "Lied $id") = cloud.put(
        "users/mia/plays/${t}_${fnvHash("youtube:$id")}",
        obj("t" to t, "s" to 180, "d" to 180, "src" to "youtube", "id" to id, "title" to title, "artist" to "Band $id", "dev" to "pc"), "at",
    )

    @Test
    fun firstSyncUnitesBothSides() {
        pcPlay(now - 5000, "a")
        pcPlay(now - 4000, "b")
        val phone = Device()
        phone.hear("c")
        phone.hear("/sdcard/geheim.mp3", "local")
        phone.login().ok()
        assertEquals(setOf("a", "b", "c", "/sdcard/geheim.mp3"), phone.ids().toSet())
        assertEquals(4, cloud.ids("users/mia/plays").size)
        // Der Speicherort bleibt am Gerät
        assertFalse(cloud.docs.values.any { "geheim.mp3" in it.at("id").toString() })
        assertTrue(cloud.docs.keys.contains("users/mia/plays/${phone.plays.load().last().playKey}"))
        assertEquals(4, phone.history.entries.value.size + 2)

        // Danach gibt es nichts mehr zu tun
        phone.ok()
        val before = cloud.writes
        phone.ok(false)
        phone.restart().ok()
        assertEquals(before, cloud.writes)
        assertEquals(4, phone.ids().size)
    }

    @Test
    fun twoPhonesStayEqual() {
        val a = Device().login().ok()
        val b = Device().login().ok()
        a.hear("x")
        a.ok(false)
        b.ok(false)
        b.hear("/musik/y.mp3", "local")
        b.ok(false)
        a.ok(false)
        a.ok(false)
        assertEquals(listOf("x", fnvHash("/musik/y.mp3")), a.ids())
        assertEquals(2, cloud.ids("users/mia/plays").size)
        assertEquals(20L to 20L, a.total() to b.total())
        // Was der eine gehört hat, ist für den anderen nicht mehr neu
        b.hear("x", "spotify")
        assertEquals(20L, b.total())
        // Neu angemeldet mit denselben Daten: nichts doppelt
        val again = a.restart()
        again.ok()
        assertEquals(2, cloud.ids("users/mia/plays").size)
    }

    @Test
    fun manyPlaysInPages() {
        repeat(2300) { pcPlay(now - 10_000_000 + it, "n$it") }
        val phone = Device()
        repeat(900) { phone.plays.add(Play(now - 20_000_000 + it, 100, "youtube", "m$it", "Titel $it")) }
        phone.login().ok()
        assertEquals(3200, phone.ids().size)
        assertEquals(3200, cloud.ids("users/mia/plays").size)
        phone.ok(false)
        val reads = cloud.reads
        phone.ok(false)
        assertTrue("${cloud.reads - reads}", cloud.reads - reads < 5)
    }

    @Test
    fun noPointsForSongsKnownOnThePc() {
        pcPlay(now - 1000, "alt")
        val phone = Device().login()
        phone.points.hold = true
        phone.hear("alt")
        phone.hear("neu")
        assertEquals(0L, phone.total())
        phone.ok()
        assertEquals(10L, phone.total())
        assertEquals(1, cloud.ids("users/mia/points").size)
        assertEquals("10", cloud.data("scores/mia").str("total"))
        assertEquals("mia", cloud.data("scores/mia").str("name"))
    }

    @Test
    fun earlierBookingWins() {
        val a = Device().login().ok()
        val b = Device().login().ok()
        cloud.offline = true
        a.hear("s")
        b.hear("s")
        b.sync()
        assertEquals(Cause.OFFLINE, b.sync.status.value.problem)
        cloud.offline = false
        b.ok()
        a.ok()
        b.ok()
        val booking = cloud.data("users/mia/points/${cloud.ids("users/mia/points").single()}")
        assertEquals(a.account.session.value?.device, booking.str("dev"))
        assertEquals(10L to 10L, a.total() to b.total())
        assertEquals("10", cloud.data("scores/mia").str("week"))
    }

    @Test
    fun switchedOffPointsDisappearForFriends() {
        val phone = Device().login()
        phone.points.hold = true
        phone.hear("s")
        phone.ok()
        assertNotNull(cloud.data("scores/mia"))
        phone.settings.update { it.copy(modules = mapOf("points" to false)) }
        phone.ok()
        assertNull(cloud.data("scores/mia"))
    }

    @Test
    fun settingsFromThePcWinAtFirst() {
        cloud.put(
            "users/mia/state/settings",
            obj(
                "device" to "pc", "values" to obj("accent" to "#00ff00", "playbackRate" to 1, "startView" to "explorer", "modules" to obj("points" to true, "discord" to false)),
                "changed" to obj("accent" to 50, "playbackRate" to 50, "startView" to 50, "modules" to 50),
            ),
            "syncedAt",
        )
        val phone = Device()
        phone.settings.update { it.copy(accent = "#111111", theme = "light", streamQuality = "low") }
        phone.login().ok()
        assertEquals("#00ff00" to "light", phone.settings.value.accent to phone.settings.value.theme)
        val doc = cloud.data("users/mia/state/settings")
        assertEquals(SHARED_SETTINGS.toSet(), (doc.at("values") as JsonObject).keys)
        assertEquals("light", doc.str("values", "theme"))
        // Was das Handy nicht kennt, bleibt stehen
        assertEquals("explorer", doc.str("values", "startView"))
        phone.settings.update { it.copy(modules = it.modules + ("friends" to false)) }
        now += 1000
        phone.ok()
        assertEquals("false", cloud.data("users/mia/state/settings").str("values", "modules", "discord"))
        assertEquals("false", cloud.data("users/mia/state/settings").str("values", "modules", "friends"))
    }

    @Test
    fun newestSettingWinsEvenAfterBeingOffline() {
        val a = Device().login().ok()
        val b = Device().login().ok()
        cloud.offline = true
        now += 60_000
        a.settings.update { it.copy(accent = "#aaaaaa", autoplay = false) }
        a.sync.noteSettings(now)
        a.sync()
        cloud.offline = false
        now += 60_000
        b.settings.update { it.copy(accent = "#bbbbbb") }
        b.ok()
        now += 60_000
        a.ok()
        b.ok()
        assertEquals("#bbbbbb" to false, a.settings.value.accent to a.settings.value.autoplay)
        assertEquals("#bbbbbb" to false, b.settings.value.accent to b.settings.value.autoplay)
    }

    @Test
    fun challengesAreUnitedAndPayOnce() {
        val a = Device().login().ok()
        val key = runBlocking { a.points.week().weekKey }
        val path = "users/mia/state/challenges-$key"
        assertEquals(key.toString(), cloud.data(path).str("weekKey"))
        // Der PC hat dieselbe Woche schon weiter
        val days = JsonArray(listOf("1", "2", "3", "4").map(::text))
        cloud.put(path, obj("weekKey" to key, "chosen" to JsonArray(listOf("days", "discover").map(::text)), "progress" to obj("days" to days)), "syncedAt")
        a.hear("s")
        a.ok()
        assertEquals(5, cloud.data(path).strings("progress", "days").size)
        assertEquals(listOf("days", "discover"), runBlocking { a.points.week().chosen })
        val b = Device().login().ok().ok()
        assertEquals(1, cloud.ids("users/mia/points").count { it == "ch_days_$key" })
        assertEquals(40L to 40L, a.total() to b.total())
    }

    @Test
    fun otherDeviceCreatesTheWeekFirst() {
        val a = Device().login()
        val key = runBlocking { a.points.week().weekKey }
        val path = "users/mia/state/challenges-$key"
        // Genau zwischen Nachsehen und Anlegen
        val pc = obj("weekKey" to key, "chosen" to JsonArray(listOf("days", "rare_artists").map(::text)), "progress" to obj())
        a.hear("t")
        cloud.onCreate = path to pc
        a.ok()
        assertEquals(listOf("days", "rare_artists"), runBlocking { a.points.week().chosen })
        assertEquals(listOf("days", "rare_artists"), cloud.data(path).strings("chosen"))
        assertEquals(1, cloud.data(path).strings("progress", "days").size)
    }

    @Test
    fun otherAccountGetsEverythingAndNothingLeaks() {
        val phone = Device().login()
        phone.points.hold = true
        phone.hear("s")
        phone.ok()
        phone.account.logout()
        phone.sync()
        phone.login("tom").ok()
        assertEquals(1 to 1, cloud.ids("users/tom/plays").size to cloud.ids("users/tom/points").size)
        // Zurück beim ersten Konto: nichts doppelt
        phone.account.logout()
        phone.login().ok()
        assertEquals(1, cloud.ids("users/mia/plays").size)
    }

    @Test
    fun resumeOnTheOtherDevice() = runBlocking {
        val a = Device().login()
        val b = Device().login()
        val writer = ResumeSync(a.account, "Pixel 8") { now }
        val songs = (0 until 300).map { Track(source = if (it == 149) "local" else "youtube", id = "$it", title = "Song $it", duration = 200.0, path = "/x/$it") }
        assertFalse(writer.due(songs[150], 3.0))
        assertTrue(writer.due(songs[150], 6.0))
        assertFalse(writer.due(songs[150], 7.0))
        writer.upload(PlayQueue(songs, 150, repeat = Repeat.ALL), 188.7, true)
        val doc = cloud.data("users/mia/state/resume")
        assertEquals(listOf("Pixel 8", "android", "20", "all"), listOf("deviceName", "platform", "index", "repeat").map { doc.str(it) })
        assertFalse("/x/" in doc.toString())

        assertNull(ResumeSync(a.account, "Pixel 8") { now }.offer())
        val offer = ResumeSync(b.account, "Zweites") { System.currentTimeMillis() }.offer()!!
        assertEquals("Am anderen Handy gehört: Song 150 · 3:08", offer.text)
        assertEquals(100, offer.resume.queue.size)
        assertEquals("150" to Repeat.ALL, offer.resume.toQueue().current?.id to offer.resume.repeat)
        assertFalse(b.sync.ask("mia", offer.syncedAt))
        b.ok()
        assertTrue(b.sync.ask("mia", offer.syncedAt))
        assertFalse(b.sync.ask("mia", offer.syncedAt))
        assertFalse(b.restart().sync.ask("mia", offer.syncedAt))

        // Pause zählt einmal, ein nur wiederhergestellter Song gar nicht
        assertTrue(writer.paused(songs[150]))
        assertFalse(writer.paused(songs[150]))
        assertFalse(ResumeSync(b.account, "").paused(songs[150]))
        assertNull(ResumeSync.cloudQueue(songs, 149))
    }

    /** So schreibt der PC (`resume_upload` in `native/src/devices.rs` auf seinem Branch) */
    @Test
    fun offerFromThePc() {
        val queue = """[{"source":"youtube","id":"x9xQZQn-3ok","title":"Not Afraid","artist":"Eminem","album":null,"duration":249.0,"artworkUrl":null}]"""
        fun doc(vararg more: Pair<String, Any>) = JsonObject(
            obj("device" to "pc", "deviceName" to "PC", "platform" to "windows", "position" to 188.0, "playing" to true, "queue" to queue, "index" to 0, "shuffle" to true, "repeat" to "off", "syncedAt" to "2026-12-09T12:00:00.123456Z") + obj(*more),
        )
        val at = java.time.Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()
        val offer = Offer.of(doc(), "handy", at)!!
        assertEquals("Am PC gehört: Not Afraid · 3:08", offer.text)
        assertTrue(offer.resume.shuffle)
        assertNull(Offer.of(doc(), "pc", at))
        assertNull(Offer.of(doc(), "handy", at + 14L * 24 * 3600_000))
        assertNull(Offer.of(doc("index" to 3), "handy", at))
        assertNull(Offer.of(doc("queue" to "kaputt"), "handy", at))
        assertNull(Offer.of(null, "handy", at))
    }

    @Test
    fun sameValues() {
        assertTrue(same(JsonPrimitive(1), JsonPrimitive(1.0)))
        assertFalse(same(text("1"), JsonPrimitive(1)))
        assertEquals(buildJsonObject { put("a", true) }, AppJson.parseToJsonElement("""{"a":true}"""))
    }
}
