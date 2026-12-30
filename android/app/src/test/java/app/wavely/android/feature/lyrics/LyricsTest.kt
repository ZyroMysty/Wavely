package app.wavely.android.feature.lyrics

import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.youtube.YtLyrics
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class LyricsTest {
    private val server = MockWebServer()
    private val song = Track(source = "youtube", id = "x", title = "Stan (feat. Dido) [Official Video]", artist = "Eminem, Dido", duration = 404.4)

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun source(youtube: suspend (Track) -> YtLyrics? = { null }) = LyricsSource(OkHttpClient(), youtube, server.url("api").toString())
    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse(code, body = body))

    @Test
    fun lrcWithSeveralStampsAndPauses() {
        val lines = LyricsSource.parseLrc("[ar:Eminem]\n[00:12.50] Zwei\n[00:01.00][01:00] Eins\n[00:30.00]\nohne Zeit")
        assertEquals(listOf(LyricLine(1.0, "Eins"), LyricLine(12.5, "Zwei"), LyricLine(30.0, ""), LyricLine(60.0, "Eins")), lines)
        val lyrics = Lyrics(lines, null, "")
        assertEquals(listOf(-1, 0, 1, 3), listOf(0.9, 1.0, 29.9, 500.0).map(lyrics::lineAt))
    }

    @Test
    fun titlesAreCleaned() {
        assertEquals("Stan", LyricsSource.cleanTitle(song.title))
        assertEquals("Hello", LyricsSource.cleanTitle("Hello - Remastered 2011"))
        assertEquals("(Intro)", LyricsSource.cleanTitle("(Intro)"))
        assertEquals("Eminem", LyricsSource.firstArtist(song))
    }

    @Test
    fun exactHitThenSearch() = runBlocking {
        answer("""{"syncedLyrics":"[00:01.00] a","plainLyrics":"a"}""")
        assertEquals("a", source().get(song)?.lines?.single()?.text)
        assertEquals("/api/get?track_name=Stan&artist_name=Eminem&duration=404", server.takeRequest().target)

        answer("{}", 404)
        answer("""[{"duration":100,"syncedLyrics":"[00:01.00] falsch"},{"duration":405,"plainLyrics":"nur Text"},{"duration":400,"syncedLyrics":"[00:02.00] richtig"}]""")
        assertEquals("richtig", source().get(song)?.lines?.single()?.text)
    }

    @Test
    fun youtubeAsFallback() = runBlocking {
        answer("{}", 404)
        answer("[]")
        assertEquals(Lyrics(emptyList(), "Text", "LyricFind"), source { YtLyrics("Text", "LyricFind") }.get(song))
        answer("{}", 404)
        answer("[]")
        assertNull(source { throw WavelyException(Cause.UNAVAILABLE, "nichts") }.get(song))
        // LRCLIB gestört und YouTube ohne Text: kein „gibt es nicht“ behaupten
        answer("", 500)
        assertEquals(Cause.SERVICE_DOWN, Problem.classify(runCatching { source().get(song) }.exceptionOrNull()!!))
    }
}
