package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.newHttpClient
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.player.ChunkedStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Gegen das echte YouTube Music, ohne Anmeldung. Nur auf Wunsch: `gradlew testDebugUnitTest -Plive` */
class YtLiveTest {
    private val http = newHttpClient()
    private val login = YtLogin(JsonFiles(Files.createTempDirectory("wavely").toFile()), http) { null }
    private val music = YtMusic(InnerTube(http) { login.cookies }, login)

    @Before
    fun onlyOnRequest() = assumeTrue(System.getProperty("wavely.live") == "true")

    @Test
    fun search() = runBlocking {
        val r = music.search("Eminem Not Afraid")
        r.tracks.take(5).forEach(::println)
        println(r.albums.take(3)); println(r.artists.take(3)); println(r.playlists.take(3))
        val first = r.tracks.first()
        assertEquals("Not Afraid", first.title)
        assertEquals("Eminem", first.artist)
        assertTrue(first.duration > 200 && first.albumId != null && first.artists.first().id != null && first.artworkUrl != null)
        assertTrue(r.albums.isNotEmpty() && r.artists.isNotEmpty() && r.playlists.isNotEmpty())
        println(music.suggestions("emin"))
    }

    @Test
    fun artistAndAlbum() = runBlocking {
        val card = music.search("Daft Punk").artists.first()
        val a = music.artist(card.id)
        println("${a.name}: ${a.tracks.size} Songs, ${a.albums.map { it.title }} / ${a.singles.map { it.title }} / ${a.playlists.size} / ${a.similar.map { it.name }} / ${a.allSongsPlaylistId}")
        println(a.tracks.first())
        assertTrue(a.tracks.isNotEmpty() && a.albums.isNotEmpty() && a.similar.isNotEmpty())
        val album = music.album(a.albums.first { it.title.contains("Random") }.id)
        println(album.info); album.tracks.forEach(::println)
        assertTrue(album.tracks.size >= 13 && album.tracks.all { it.duration > 0 && it.artist != null && it.artworkUrl != null })
    }

    @Test
    fun longPlaylist() = runBlocking {
        val p = music.playlist("PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI")
        println("${p.info}: ${p.tracks.size}")
        assertTrue(p.tracks.size > 100)
    }

    @Test
    fun homeAndRadio() = runBlocking {
        val h = music.home()
        println("Top ${h.top.map { it.title }}\nTrend ${h.trending.map { it.title }}\n${h.artists}\n${h.newAlbums.take(3)}")
        assertTrue(h.top.isNotEmpty() && h.newAlbums.isNotEmpty())
        val radio = music.radio(h.top.first().id)
        println(radio.take(3))
        assertTrue(radio.size > 5 && radio.all { it.duration > 0 })
    }

    @Test
    fun lyrics() = runBlocking {
        val id = music.searchTracks("Eminem Not Afraid").first().id
        val text = music.lyrics(id)
        println("${text?.source}: ${text?.text?.length} Zeichen")
        assertTrue(text != null && text.text.length > 500)
    }

    @Test
    fun stream() = runBlocking {
        val id = music.searchTracks("Eminem Not Afraid").first().id
        val streams = YtStreams(http) { "high" }
        println(streams.get(id))
        // Ein ganzer Song, genau so wie der Player ihn liest
        val stream = ChunkedStream(http) { refresh -> runBlocking { streams.get(id, refresh) } }
        val length = stream.open(0)
        val buffer = ByteArray(64 * 1024)
        var read = 0L
        while (true) read += stream.read(buffer, 0, buffer.size).takeIf { it > 0 } ?: break
        stream.close()
        println("$read von $length Bytes")
        assertTrue(length > 1_000_000)
        assertEquals(length, read)
    }

    @Test
    fun unavailable() = runBlocking {
        val error = runCatching { YtStreams(http) { "high" }.get("AAAAAAAAAAA") }.exceptionOrNull()!!
        println(error)
        assertEquals(Cause.UNAVAILABLE, Problem.classify(error))
    }

    @Test
    fun moods() = runBlocking {
        val moods = music.moods()
        println(moods.map { "${it.name}${if (it.mood) "" else " (Genre)"}" })
        app.wavely.android.feature.home.Mood.entries.forEach { m -> assertTrue(m.label, m.find(moods) != null) }
        val tracks = music.moodTracks(app.wavely.android.feature.home.Mood.CHILL.find(moods)!!.params)
        println("${tracks.size}: ${tracks.take(5).map { it.title }}")
        assertTrue(tracks.size >= 30)
    }

    @Test
    fun artistReleases() = runBlocking {
        val card = music.search("Eminem").artists.first()
        val list = music.artistReleases(card.id)
        println(list.take(5))
        assertTrue(list.any { it.year != null } && list.all { it.subtitle!!.contains("Eminem") })
        val date = music.releaseDate(list.first().id)
        println(java.time.Instant.ofEpochMilli(date!!))
    }

    @Test
    fun hidesUnpopularAndAi() = runBlocking {
        val strict = YtMusic(InnerTube(http) { login.cookies }, login) { true }
        val all = music.search("ai song suno").tracks
        val some = strict.search("ai song suno").tracks
        println("${all.size} -> ${some.size}: ${some.map { it.title }}")
        assertTrue(some.size < all.size && some.none(::looksLikeAi))
        assertTrue(strict.search("Eminem Not Afraid").tracks.any { it.title == "Not Afraid" })
    }

    /** Liest Wavely das aktuelle Player-Skript noch? (Ausgeführt wird es nur am Handy.) */
    @Test
    fun playerScript() = runBlocking {
        val script = PlayerScript.load(http)
        println("Zeitstempel ${script.timestamp}, ${script.code.length} Zeichen")
        assertTrue(script.timestamp > 20_000 && "wavelySolve" in script.code)
    }

    private class FakeAccount : AccountStreams {
        val asked = mutableListOf<String>()
        override val loggedIn = true
        override suspend fun premium(id: String): YtStream? {
            asked += id
            throw java.io.IOException("abgelehnt")
        }
        override suspend fun ageRestricted(id: String, quality: String) = YtStream("https://alter", null, 1, System.nanoTime(), quality, true)
    }

    @Test
    fun premiumFallsBackAndAgeUsesTheAccount() = runBlocking {
        val account = FakeAccount()
        val streams = YtStreams(http, account) { "premium" }
        assertTrue(streams.get("-grPV-Fae6I").bitrate in 100..200)
        streams.get("Ngng8UyyaGQ")
        assertEquals(listOf("-grPV-Fae6I"), account.asked)
        assertEquals("https://alter", streams.get(AGE).url)
        val problem = runCatching { YtStreams(http) { "high" }.get(AGE) }.exceptionOrNull()
        assertEquals(Cause.AGE_RESTRICTED, Problem.classify(problem!!))
    }

    private companion object {
        /** Song ab 18, derselbe wie in den Tests der PC-App */
        const val AGE = "0NSFaermimM"
    }
}
