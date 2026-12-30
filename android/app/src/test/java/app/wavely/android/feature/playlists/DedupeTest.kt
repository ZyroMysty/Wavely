package app.wavely.android.feature.playlists

import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dieselben Fälle wie in `native/src/dedupe.rs` und `sort.rs` */
class DedupeTest {
    private fun track(source: String, id: String, title: String, artist: String, duration: Double) =
        Track(source, id, title, artist, listOf(ArtistRef(null, artist)), duration = duration)

    private fun same(a: Track, b: Track) = Dedupe.sameSong(a, b)

    @Test
    fun sameSongFromDifferentSources() {
        val yt = track("youtube", "abc", "Blinding Lights (Official Video)", "The Weeknd", 202.0)
        val sp = track("spotify", "123", "Blinding Lights", "The Weeknd", 200.0)
        assertTrue(same(yt, sp))
        assertTrue(same(yt, track("local", "C:/x.mp3", "blinding lights", "The Weeknd", 0.0)))
        assertTrue(same(track("soundcloud", "9", "The Weeknd - Blinding Lights [Lyrics]", "The Weeknd", 203.0), sp))
        assertFalse(same(yt, track("youtube", "x", "Blinding Lights", "Someone Else", 202.0)))
    }

    @Test
    fun extrasAreIgnored() {
        val a = track("youtube", "a", "Stay (feat. Justin Bieber)", "The Kid LAROI", 141.0)
        val b = track("spotify", "b", "STAY", "The Kid LAROI, Justin Bieber", 138.0)
        assertTrue(same(a, b))
        assertTrue(same(a, track("youtube", "c", "Stay ft. Justin Bieber - Official Music Video", "The Kid LAROI", 143.0)))
        assertTrue(same(b, track("youtube", "d", "Stay [Official Audio] (HD)", "The Kid LAROI", 141.0)))
        val hello = track("youtube", "a", "Hello", "Adele - Topic", 295.0)
        assertFalse(same(hello, track("youtube", "b", "Adele - Hello (Official Music Video)", "AdeleVEVO", 367.0)))
        assertTrue(same(hello, track("spotify", "c", "Hello", "Adele", 295.5)))
        assertTrue(same(track("spotify", "a", "Über den Wolken", "Reinhard Mey", 230.0), track("youtube", "b", "Uber den Wolken!", "Reinhard Mey", 231.0)))
        assertTrue(same(track("youtube", "c", "Don’t Stop Me Now", "Queen", 210.0), track("spotify", "d", "Don't Stop Me Now - Remastered 2011", "Queen", 209.0)))
    }

    @Test
    fun differentVersionsStayApart() {
        val a = track("youtube", "a", "Song", "Band", 200.0)
        for (title in listOf("Song (Live)", "Song (Acoustic)", "Song - Remix", "Another Song")) assertFalse(title, same(a, track("spotify", "b", title, "Band", 201.0)))
        assertTrue(same(a, track("spotify", "b", "Song", "Band", 195.0)))
        assertFalse(same(a, track("spotify", "b", "Song", "Band", 210.0)))
    }

    @Test
    fun findAndMerge() {
        val a = track("youtube", "a", "Song", "Band", 200.0)
        val b = track("spotify", "b", "Song (Official Video)", "Band", 201.0)
        assertEquals("b", Dedupe.findOther(a, listOf(a, b))?.id)
        assertNull(Dedupe.findOther(a, listOf(a)))
        val list = listOf(a, track("spotify", "b", "Other", "Band", 180.0), track("spotify", "c", "Song", "Band", 201.0), track("local", "d", "Other (Official Audio)", "Band", 0.0), track("youtube", "e", "Third", "Band", 100.0))
        assertEquals(listOf(0, 1, 4), Dedupe.merged(list))
    }

    private fun song(title: String, artist: String? = null, album: String? = null, duration: Double = 0.0) = Track("local", title, title, artist, album = album, duration = duration)
    private fun titles(list: List<Track>, mode: String, added: (Track) -> Long = { 0 }) = list.sortedFor(SortMode.parse(mode), { it }, added).map { it.title }

    @Test
    fun sorting() {
        for (s in listOf("title-asc", "artist-desc", "added-desc")) assertEquals(s, SortMode.parse(s).setting)
        assertEquals(SortMode(), SortMode.parse("quatsch-desc"))
        assertEquals("title-asc", SortMode.parse("title").setting)
        assertEquals("Titel Z–A", SortMode.parse("title-desc").label)
        assertEquals("Neueste zuerst", SortMode().pick(SortField.ADDED).label)

        val list = listOf(song("zebra", "Björk", "B"), song("Äpfel", "ABBA"), song("banane", null, "a"), song("Apfel", "björk", "C"))
        assertEquals(listOf("zebra", "Äpfel", "banane", "Apfel"), titles(list, ""))
        assertEquals(listOf("Äpfel", "Apfel", "banane", "zebra"), titles(list, "title-asc"))
        assertEquals(listOf("zebra", "banane", "Äpfel", "Apfel"), titles(list, "title-desc"))
        assertEquals(listOf("Äpfel", "Apfel", "zebra", "banane"), titles(list, "artist-asc"))
        assertEquals(listOf("Apfel", "zebra", "Äpfel", "banane"), titles(list, "artist-desc"))
        assertEquals(listOf("Apfel", "zebra", "banane", "Äpfel"), titles(list, "album-desc"))
        val times = listOf(song("a", duration = 200.0), song("b"), song("c", duration = 100.5), song("d", duration = 100.4))
        assertEquals(listOf("d", "c", "a", "b"), titles(times, "duration-asc"))
        assertEquals(listOf("a", "c", "d", "b"), titles(times, "duration-desc"))
        val added = mapOf("a" to 30L, "b" to 10L, "c" to 0L, "d" to 20L)
        assertEquals(listOf("a", "d", "b", "c"), titles(times, "added-desc") { added.getValue(it.title) })
    }
}
