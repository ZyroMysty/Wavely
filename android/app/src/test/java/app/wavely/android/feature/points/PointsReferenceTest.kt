package app.wavely.android.feature.points

import app.wavely.android.core.list
import app.wavely.android.core.at
import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.fnvHash
import app.wavely.android.core.str
import app.wavely.android.feature.Reference
import app.wavely.android.feature.long
import app.wavely.android.feature.recap.localDay
import app.wavely.android.feature.strings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Alle Erwartungswerte stammen aus dem Windows-Code (siehe [Reference]) */
class PointsReferenceTest {
    private val ref = Reference.json
    private val songs = ref.list("songs").mapIndexed { i, s ->
        Track(
            source = "youtube", id = "id$i", title = s.str("title")!!, artist = s.str("artist"),
            artists = s.strings("artists").map { ArtistRef(name = it) }, duration = s.str("duration")!!.toDouble(),
        )
    }

    @Test
    fun songKeysAndIds() = ref.list("songs").forEachIndexed { i, s ->
        val key = SongKey.of(songs[i])
        val title = s.str("title")
        assertEquals(title, s.str("keyTitle"), key.title)
        assertEquals(title, s.strings("keyArtists"), key.artists)
        assertEquals(title, s.str("id"), songId(songs[i]))
    }

    @Test
    fun hashes() = ref.at("hashes")!!.jsonObject.forEach { (text, hash) -> assertEquals(hash.str(), fnvHash(text)) }

    @Test
    fun periods() = ref.list("periods").forEach { p ->
        val (now, offset) = p.long(0) to p.long(1)
        assertEquals(p.long(2) to p.long(3), weekStart(now, offset))
        assertEquals(p.long(4) to p.long(5), monthStart(now, offset))
        assertEquals(p.long(6), todayStart(now, offset))
    }

    @Test
    fun limits() {
        assertEquals(ref.long("limits", "daily"), DAILY_NEW_SONGS.toLong())
        assertEquals(ref.long("limits", "maxWeek"), MAX_WEEK)
        assertEquals(ref.long("limits", "maxMonth"), MAX_MONTH)
        assertEquals(ref.long("limits", "newSong"), NEW_SONG_POINTS)
        assertEquals(ref.long("limits", "rare"), RARE_MAX_PLAYS.toLong())
        ref.list("thresholds").forEach { assertEquals(it.str(1)?.toDouble(), threshold(it.str(0)!!.toDouble())) }
    }

    @Test
    fun templatesAndChoice() {
        val expected = ref.list("templates")
        assertEquals(expected.size, TEMPLATES.size)
        expected.zip(TEMPLATES).forEach { (e, t) ->
            assertEquals(
                listOf(e.str("id"), e.str("title"), e.str("kind"), e.str("target"), e.str("bonus"), e.str("social"), e.str("bonusId")),
                listOf(t.id, t.title, t.kind.key, "${t.target}", "${t.bonus}", "${t.social}", t.bonusId(20794)),
            )
        }
        ref.list("weeks").forEach { w ->
            assertEquals(w.strings(1), chooseChallenges(w.long(0), true).map { it.id })
            assertEquals(w.strings(2), chooseChallenges(w.long(0), false).map { it.id })
        }
    }

    /** 170 gehörte Songs nacheinander: jede Entscheidung und am Ende die ganze Buchungsliste wie am PC */
    @Test
    fun sameBookings() {
        val offset = 3_600_000L
        val ledger = Ledger()
        val known = Known(Reference.plays, Reference.now, offset)
        var week = Week(ref.long("week", "weekKey"), ref.strings("week", "chosen"))
        ref.list("steps").forEachIndexed { i, step ->
            val now = Reference.now + i * 600_000L
            val n = i * 7 % 130
            val track = songs.getOrNull(i)
                ?: Track(source = listOf("youtube", "local", "spotify")[i % 3], id = "s$n", title = "Lied $n", artist = "Band ${n % 23}", duration = 180.0 + n % 60)
            val rare = known.rareArtist(track)
            val check = when (checkSong(ledger, known, track, now, offset, "geraet")) {
                Check.AWARD -> "Award(10)"
                Check.KNOWN -> "Known"
                Check.LIMIT -> "Limit"
                Check.UNKNOWN -> "Unknown"
            }
            week = week.record(Kind.DAYS, localDay(now, offset).toString())
            if (rare) week = week.record(Kind.RARE_ARTISTS, songId(track).orEmpty())
            val done = week.complete(ledger, now, offset, "geraet").map { it.id }
            assertEquals("Schritt $i", Triple(step.str(0), step.str(1).toBoolean(), step.strings(2)), Triple(check, rare, done))
        }
        val expected = AppJson.decodeFromJsonElement(Ledger.Saved.serializer(), ref.at("ledger")!!)
        assertEquals(expected.entries.sortedBy { it.id }, ledger.entries.sortedBy { it.id })
        assertEquals(AppJson.decodeFromJsonElement(Week.serializer(), ref.at("week") as JsonObject), week)
        val s = ledger.summary(Reference.now + 170 * 600_000L, offset)
        assertEquals(
            ref.strings("summary"),
            listOf(s.week, s.month, s.total, s.balance, s.songsWeek, s.songsTotal, s.weekKey, s.monthKey).map { "$it" },
        )
    }

    @Test
    fun mergeKeepsEarlierBooking() {
        fun entry(at: Long, dev: String) = Entry("ns_x", NEW_SONG, 10, at, dev = dev)
        val ledger = Ledger()
        ledger.award(entry(100, "handy"))
        assertFalse(ledger.merge(listOf(entry(200, "pc"))))
        assertEquals("handy", ledger.entries.single().dev)
        // Die frühere gilt auch in der Cloud
        assertEquals(1, ledger.unsynced().size)
        assertTrue(ledger.merge(listOf(entry(50, "pc"))))
        assertEquals("pc" to 10L, ledger.entries.single().dev to ledger.earned(0))
        assertTrue(ledger.unsynced().isEmpty())
    }

    @Test
    fun weekUnionAndNewWeek() {
        val offset = 0L
        val week = Week(20794, listOf("days")).record(Kind.DAYS, "1").record(Kind.DAYS, "1").record(Kind.SHARE, "x")
        assertEquals(mapOf("days" to listOf("1")), week.progress)
        assertEquals(listOf("1", "2"), week.union(mapOf("days" to listOf("1", "2"))).progress["days"])
        assertEquals(week, week.at(Reference.now, offset, true))
        val next = week.at(Reference.now + 7 * 86_400_000L, offset, false)
        assertEquals(20801L to emptyMap<String, List<String>>(), next.weekKey to next.progress)
    }
}
