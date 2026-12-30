package app.wavely.android.feature.home

import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.HistoryEntry
import app.wavely.android.player.PlayContext
import app.wavely.android.youtube.YtCollection
import app.wavely.android.youtube.YtMood
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun song(id: String, artist: String = "A", title: String = id, artistId: String? = null) =
    Track(source = Track.YOUTUBE, id = id, title = title, artist = artist, artists = listOf(ArtistRef(artistId, artist)), duration = 200.0)

private fun at(day: String) = LocalDate.parse(day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + 12 * 60 * 60 * 1000

class HomeTest {
    private val now = at("2026-12-30") // Mittwoch

    @Test
    fun mixesAlternateKnownAndNew() {
        val list = interleave(listOf("a", "b").map(::song), listOf("1", "2", "3").map(::song), 2).map { it.id }
        assertEquals(listOf("a", "1", "2", "b", "3"), list)
    }

    @Test
    fun sameArtistNotTwiceInARow() {
        val list = spread(listOf(song("1", "A"), song("2", "A"), song("3", "B"), song("4", "A")))
        assertEquals(listOf("1", "3", "2", "4"), list.map { it.id })
        assertEquals(2, spread(listOf(song("1"), song("2"))).size)
    }

    @Test
    fun likesAndRecentPlaysCountMore() {
        val history = listOf(HistoryEntry(song("neu"), now), HistoryEntry(song("alt"), now - 40 * DAY_MS))
        val own = ownSongs(history, setOf("alt"), listOf(song("playlist")), now)
        assertEquals(listOf("alt" to 3.5, "neu" to 1.0, "playlist" to 0.5), own.map { it.track.id to it.score })
    }

    @Test
    fun buildsMixesFromFavorites() = runBlocking {
        val own = listOf("A", "B", "C").flatMap { a -> (1..6).map { OwnSong(song("$a$it", a), 2.0) } }
        val mixes = buildMixes(own, Random(1)) { seed -> (1..20).map { song("$seed-n$it", "Neu$it") } }!!
        assertEquals(2, mixes.size)
        assertEquals("Tagesmix 1", mixes[0].title)
        assertEquals("Mit A und C", mixes[0].subtitle)
        val new = mixes.flatMap { it.tracks }.filter { "-n" in it.id }
        assertTrue(new.isNotEmpty() && new.distinctBy { it.id }.size == new.size)
        assertNull(buildMixes(own, Random(1)) { throw IOException("offline") })
        assertEquals(emptyList<DailyMix>(), buildMixes(emptyList()) { emptyList() })
    }

    @Test
    fun findsFreshReleasesAndLooksEachUpOnce() = runBlocking {
        var lookups = 0
        val albums = listOf(
            YtCollection("neu", "album", "Neu", "A", year = 2026), YtCollection("doppelt", "album", "NEU!", "A", year = 2026),
            YtCollection("alt", "album", "Alt", "A", year = 2026), YtCollection("uralt", "album", "Uralt", "A", year = 2019),
        )
        val dates = mapOf("neu" to now - 2 * DAY_MS, "doppelt" to now - 3 * DAY_MS, "alt" to now - 60 * DAY_MS)
        suspend fun find(old: Releases, at: Long) = findReleases(old, listOf("UC1"), at, LocalDate.parse("2026-12-30"), { albums }) { lookups++; dates[it] }
        val first = find(Releases(), now)!!
        assertEquals(listOf("neu"), first.items.map { it.id })
        assertEquals("A · Album · Vor 2 Tagen", first.items[0].subtitle(now))
        assertEquals(3, lookups)
        val second = find(first, now + 1000)!!
        assertEquals(3, lookups)
        assertEquals(now, second.items[0].found)
        assertNull(findReleases(first, listOf("UC1"), now, LocalDate.parse("2026-12-30"), { throw IOException() }) { null })
    }

    @Test
    fun favoriteArtistsNeedAChannel() {
        val own = listOf(OwnSong(song("1", artistId = "UC1"), 1.0), OwnSong(song("2", artistId = "UC1"), 1.0), OwnSong(song("3", artistId = "UC2"), 1.0), OwnSong(song("4"), 9.0))
        assertEquals(listOf("UC1"), favoriteArtists(own))
    }

    @Test
    fun moodBeforeGenre() {
        val list = listOf(YtMood("Party-Hits", "g", false), YtMood("Party", "m", true), YtMood("Schlafen", "s", true))
        assertEquals("m", Mood.PARTY.find(list)?.params)
        assertEquals("s", Mood.SLEEP.find(list)?.params)
        assertNull(Mood.FOCUS.find(list))
        val mix = Mood.PARTY.mix((1..9).map { song("f$it", "X") }, listOf(song("mein", "X"), song("fremd", "Y")))
        assertEquals("mein", mix.first().id)
        assertTrue(mix.none { it.id == "fremd" })
    }

    private fun play(id: String, day: String, seconds: Long = 200) = Play(at(day), seconds, 200.0, id = id, title = id, artist = "A")

    @Test
    fun automaticPlaylists() {
        val plays = listOf(play("frueher", "2026-09-01"), play("frueher", "2026-09-02"), play("frueher", "2026-09-03"), play("frueher", "2026-09-04"), play("oft", "2026-12-02"), play("oft", "2026-12-03"), play("kurz", "2026-12-28", 5), play("neu", "2026-12-29"))
        val saved = AutoPlaylist.buildAll(plays.sortedBy { it.t }, now, ZoneOffset.UTC)
        fun ids(a: AutoPlaylist) = saved.lists.getValue(a.id).tracks.map { it.id }
        assertEquals(listOf("oft", "neu"), ids(AutoPlaylist.TOP_MONTH))
        assertEquals(listOf("neu"), ids(AutoPlaylist.DISCOVERED_WEEK))
        assertEquals(listOf("frueher"), ids(AutoPlaylist.FORGOTTEN))
    }

    @Test
    fun automaticPlaylistsRenewPerPeriod() {
        val today = LocalDate.parse("2026-12-30")
        val full = BuiltAuto(List(5) { AutoSong(song("$it")) }, now, AutoPlaylist.FORGOTTEN.period(today))
        assertEquals(LocalDate.parse("2026-12-28").toEpochDay(), full.period)
        assertTrue(!AutoPlaylist.FORGOTTEN.stale(full, LocalDate.parse("2027-01-03")))
        assertTrue(AutoPlaylist.FORGOTTEN.stale(full, LocalDate.parse("2027-01-04")))
        assertTrue(AutoPlaylist.FORGOTTEN.stale(full.copy(songs = emptyList()), today))
    }

    @Test
    fun playLogContinuesTheHistory() {
        val file = Files.createTempFile("plays", ".jsonl").toFile()
        val history = listOf(HistoryEntry(song("doppelt"), at("2026-12-20")), HistoryEntry(song("vorher"), at("2026-12-01")))
        assertEquals(listOf("vorher", "doppelt"), PlayFile(file) { history }.plays().map { it.id })
        file.writeText("""{"t":${at("2026-12-10")},"s":12,"d":200.0,"src":"youtube","id":"log","title":"Log","artist":"A","album":null,"art":null}""" + "\nkaputt\n")
        assertEquals(listOf("vorher", "log"), PlayFile(file) { history }.plays().map { it.id })
        file.delete()
        assertEquals(2, PlayFile(file) { history }.plays().size)
    }

    @Test
    fun recentListFollowsPlayback() {
        val tracks = (0 until 300).map { song("$it") }
        val list = RecentList.of(PlayContext("k", "Liste", "Album"), tracks, 100, 12.7, now)
        assertEquals(150, list.queue.size)
        assertEquals("100", list.current?.id)
        assertEquals(12.0, list.position, 0.0)
        assertEquals("105", list.at(song("105"), 3.0, now).current?.id)
        val auto = list.at(song("autoplay"), 3.0, now)
        assertEquals("autoplay", auto.current?.id)
        assertNotNull(auto.queue.first())
    }
}
