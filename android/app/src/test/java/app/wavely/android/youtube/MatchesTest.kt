package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MatchesTest {
    private fun yt(id: String, title: String, artist: String, seconds: Double) = Track("youtube", id, title, artist, listOf(ArtistRef(null, artist)), duration = seconds)
    private val song = Track("spotify", "s1", "Blinding Lights - Remastered 2020", "The Weeknd, Gast", duration = 200.0)

    @Test
    fun choosesLengthTitleAndArtist() {
        val found = listOf(
            yt("live", "Blinding Lights (Live)", "The Weeknd", 260.0),
            yt("cover", "Blinding Lights", "Coverband", 201.0),
            yt("right", "Blinding Lights", "The Weeknd", 201.0),
        )
        assertEquals("right", Matches.best(song, found)?.id)
        assertNull(Matches.best(song, emptyList()))
        assertEquals("notafraid", Matches.normalize("Not Afraid (Official Video) [HD]"))
    }

    @Test
    fun remembersTheMatch() = runBlocking {
        val files = JsonFiles(Files.createTempDirectory("wavely").toFile())
        val queries = mutableListOf<String>()
        val search: suspend (String) -> List<Track> = { queries += it; listOf(yt("right", "Blinding Lights", "The Weeknd", 201.0)) }
        assertEquals("right", Matches(files, search).videoId(song))
        assertEquals("right", Matches(files, search).videoId(song))
        assertEquals(listOf("The Weeknd Blinding Lights - Remastered 2020"), queries)
        assertEquals("abc", Matches(files, search).videoId(yt("abc", "", "", 0.0)))
    }

    @Test
    fun nothingFoundIsUnavailable() {
        val files = JsonFiles(Files.createTempDirectory("wavely").toFile())
        val error = runCatching { runBlocking { Matches(files) { emptyList() }.videoId(song) } }.exceptionOrNull()
        assertEquals(Cause.UNAVAILABLE, (error as WavelyException).reason)
    }
}
