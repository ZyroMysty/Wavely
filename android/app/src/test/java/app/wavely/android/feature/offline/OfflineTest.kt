package app.wavely.android.feature.offline

import app.wavely.android.core.Cause
import app.wavely.android.core.Messages
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.youtube.YtStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val data = ByteArray(1_300_000) { (it * 31 % 251).toByte() }
    private val ranges = CopyOnWriteArrayList<String>()
    /** Ab diesem Byte antwortet der Server mit einem Fehler */
    private var brokenFrom = Int.MAX_VALUE
    private var bitrate = 128
    private val failed = CopyOnWriteArrayList<Pair<String, Cause>>()

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.headers["Range"] ?: return MockResponse.Builder().body("bild").build()
                ranges += range
                val (a, b) = range.removePrefix("bytes=").split("-").map(String::toInt)
                if (a >= brokenFrom) return MockResponse(503)
                val end = minOf(b + 1, data.size)
                return MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $a-${end - 1}/${data.size}").body(Buffer().write(data, a, end - a)).build()
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun offline() = Offline(JsonFiles(folder.root), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, Messages(), { false }) {}

    private fun downloader(offline: Offline) = Downloader(offline, OkHttpClient(), { it.id }, { id, _ ->
        if (id == "weg") throw WavelyException(Cause.UNAVAILABLE, "gelöscht")
        YtStream(server.url("/$id").toString(), "audio/webm", bitrate, System.nanoTime())
    }) { t, cause -> failed += t.id to cause }

    private fun track(id: String) = Track(Track.YOUTUBE, id, "Titel $id", artworkUrl = server.url("/bild-$id").toString())

    private fun song(id: String) = File(folder.root, "offline/$id.webm")

    @Test
    fun downloadsSongsAndCovers() = runBlocking {
        val offline = offline()
        offline.save(listOf(track("a"), track("weg"), track("b")), OfflineCollection("l", "playlist", "Liste"))
        assertNull(offline.file(track("a")))
        assertEquals(Downloader.Outcome.DONE, downloader(offline).run())
        assertArrayEquals(data, offline.file(track("a"))!!.readBytes())
        assertArrayEquals(data, offline.file(track("b"))!!.readBytes())
        assertEquals(listOf("weg" to Cause.UNAVAILABLE), failed.toList())
        assertEquals(listOf("a", "b"), offline.value.collection("l")!!.trackIds)
        assertEquals("bild", offline.cover(track("a").artworkUrl!!)!!.readText())
        // Gleiche ID bei einem anderen Dienst ist ein anderer Song
        assertNull(offline.file(track("a").copy(source = "spotify")))
        // Nach dem Neustart ist alles noch da
        assertNotNull(offline().file(track("b")))
        assertNotNull(offline().cover(track("b").artworkUrl!!))
    }

    @Test
    fun continuesWhereItStopped() = runBlocking {
        brokenFrom = 1024 * 1024
        offline().run { save(listOf(track("a"))); assertEquals(Downloader.Outcome.RETRY, downloader(this).run()) }
        assertFalse(song("a").exists())
        brokenFrom = Int.MAX_VALUE
        ranges.clear()
        // Neu gestartete App
        val offline = offline()
        assertEquals(listOf("a"), offline.value.pending.map { it.id })
        assertEquals(Downloader.Outcome.DONE, downloader(offline).run())
        assertTrue(ranges.single().startsWith("bytes=1048576-"))
        assertArrayEquals(data, song("a").readBytes())
    }

    @Test
    fun startsOverWithAnotherFormat() = runBlocking {
        brokenFrom = 1024 * 1024
        offline().run { save(listOf(track("a"))); downloader(this).run() }
        brokenFrom = Int.MAX_VALUE
        bitrate = 64
        ranges.clear()
        downloader(offline()).run()
        assertTrue(ranges.first().startsWith("bytes=0-"))
        assertArrayEquals(data, song("a").readBytes())
    }

    @Test
    fun removingKeepsWhatIsStillNeeded() = runBlocking {
        val offline = offline()
        offline.save(listOf(track("a"), track("b")), OfflineCollection("1", "album", "Album"))
        offline.save(listOf(track("b"), track("c")), OfflineCollection("2", OfflineCollection.WAVELY, "Liste"))
        offline.save(listOf(track("a")))
        downloader(offline).run()
        offline.change { it.removeCollection("1") }
        assertEquals(setOf("a", "b", "c"), offline.value.done)
        offline.change { it.removeCollection("2") }
        assertEquals(setOf("a"), offline.value.done)
        assertTrue(song("a").exists())
        assertFalse(song("b").exists())
        offline.clear()
        assertFalse(song("a").exists())
        assertNull(offline.cover(track("a").artworkUrl!!))
    }

    @Test
    fun followsWavelyPlaylist() {
        val offline = offline()
        offline.save(listOf(track("a"), track("b")), OfflineCollection("l", OfflineCollection.WAVELY, "Liste"))
        offline.change { it.removeTrack("a") }
        offline.refresh("l", "Neu", null, listOf(track("c"), track("a"), track("b")))
        // Einzeln Entferntes kommt nicht zurück
        assertEquals(listOf("c", "b"), offline.value.collection("l")!!.trackIds)
        assertEquals("Neu", offline.value.collection("l")!!.title)
        offline.refresh("l", "Neu", null, listOf(track("c")))
        assertEquals(setOf("c"), offline.value.tracks.keys)
    }

    @Test
    fun oddIdsBecomeSafeFileNames() {
        assertEquals("dQw4w9WgXcQ", Offline.fileName("dQw4w9WgXcQ"))
        assertTrue(Offline.fileName("../../etc/x").matches(Regex("[0-9a-f]{40}")))
    }
}
