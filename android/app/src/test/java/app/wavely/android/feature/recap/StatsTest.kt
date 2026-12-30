package app.wavely.android.feature.recap

import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.Play
import app.wavely.android.core.str
import app.wavely.android.feature.Reference
import app.wavely.android.feature.long
import app.wavely.android.feature.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsTest {
    private val now = Reference.now

    private fun play(t: Long, s: Long, id: String, artist: String) = Play(t, s, "youtube", id, "Song $id", artist)
    private fun month(plays: List<Play>) = Stats.compute(plays, Period.of(Range.MONTH, now, 0), 0)

    /** Alle Zahlen, Folien und Texte der Story müssen denen am PC gleichen */
    @Test
    fun sameAsOnThePc() {
        for (story in Reference.json.list("stories")) {
            val range = Range.valueOf(story.str("range")!!.uppercase())
            val offset = story.long("offset")
            val period = Period.of(range, now, offset)
            assertEquals(listOf(story.long("period", 0), story.long("period", 1)), listOf(period.since, period.until))
            assertEquals(story.strings("period", 2).map { it.toLong() }, period.previous?.toList().orEmpty())
            val s = Stats.compute(Reference.plays, period, offset)!!
            val e = story.at("stats")
            assertEquals(e.long("seconds"), s.seconds)
            assertEquals(e.str("previous"), s.previousSeconds?.toString())
            assertEquals(e.str("change"), s.changePercent?.toString())
            assertEquals(e.long("days"), s.days.toLong())
            assertEquals(e.list("top").map { it.strings() }, s.topSongs.map { listOf(it.play.key, "${it.plays}", "${it.seconds}") })
            assertEquals(e.long("weekday"), s.topSongWeekday.toLong())
            val artist = { a: ArtistStat -> listOf(a.name, "${a.seconds}", "${a.songs}", a.art) }
            assertEquals(e.list("artists").map { it.strings() }, s.topArtists.map(artist))
            assertEquals(e.list("new").map { it.strings() }, s.newArtists.orEmpty().map(artist))
            assertEquals(e.strings("hours"), s.hours.map { "$it" })
            assertEquals(e.long("peak"), s.peakHour.toLong())
            assertEquals(e.str("type") to e.str("typeText"), s.listenerType.title to s.listenerType.text)
            assertEquals(
                e.strings("moment"),
                when (val m = s.moment) {
                    is Moment.Earworm -> listOf("earworm", m.song.key, "${m.plays}", "${m.day}")
                    is Moment.Comeback -> listOf("comeback", m.song.key, "${m.days}", "${m.plays}")
                    null -> emptyList()
                },
            )
            assertEquals(e.list("sources").map { it.strings() }, s.sources.map { listOf(it.first, "${it.second}") })
            assertEquals(story.strings("slides"), slidesFor(s, 3).map { it.name.lowercase().replace('_', '-') })
            val t = StoryTexts.of(s, range, now, offset)
            val x = story.at("texts")
            assertEquals(
                listOf("intro", "rangeShort", "hours", "compare", "compareSign", "days", "songValue", "songExtra", "artistValue", "artistExtra", "typeExtra", "momentText", "playlistName").map { x.str(it) },
                listOf(t.intro, t.rangeShort, t.hours, t.compare, "${t.compareSign}", t.days, t.songValue, t.songExtra, t.artistValue, t.artistExtra, t.typeExtra, t.moment, t.playlistName),
            )
        }
        for (n in Reference.json.list("numbers")) assertEquals(n.str(1), formatNumber(n.long(0)))
        for (p in Reference.json.list("percent")) assertEquals(p.str(2), percent(p.long(0), p.long(1)))
        for (c in Reference.json.list("colors")) {
            val (r, g, b) = c.strings(0).map { it.toInt() }
            val pixels = IntArray(20) { if (it % 3 == 0) (255 shl 24) or (r shl 16) or (g shl 8) or b else 0xFF5A5C5E.toInt() }
            val color = coverColor(pixels)
            assertEquals(c.strings(1).map { it.toInt() }, color?.let { listOf(it shr 16 and 255, it shr 8 and 255, it and 255) }.orEmpty())
        }
    }

    @Test
    fun momentsLikeTheTestsOnThePc() {
        val day = now - 5 * DAY
        val earworm = month(listOf(play(day, 100, "ohr", "A"), play(day + 1, 100, "ohr", "A"), play(day + 2, 100, "ohr", "A"), play(day + DAY, 100, "b", "B")))
        assertEquals(3, (earworm!!.moment as Moment.Earworm).plays)
        val back = month(listOf(play(now - 150 * DAY, 100, "x", "A"), play(now - 3 * DAY, 100, "x", "A"), play(now - 2 * DAY, 100, "y", "B"), play(now - 2 * DAY + 1, 100, "y", "B")))
        assertEquals(147, (back!!.moment as Moment.Comeback).days)
        assertNull(month(listOf(play(day, 100, "a", "A"), play(day + DAY, 100, "b", "B")))!!.moment)
    }

    @Test
    fun streakAndEmptyPeriod() {
        val s = month(listOf(1, 2, 3, 6, 7).map { play(now - it * DAY, 60, "$it", "A") })!!
        assertEquals(3, s.streak)
        assertEquals(5, s.days)
        assertEquals(300, s.weekdays.sum())
        assertNull(month(listOf(play(now - 40 * DAY, 60, "a", "A"))))
        assertEquals(ListenerType.ALL_DAY, ListenerType.of(LongArray(24)))
    }

    @Test
    fun shortWeekUsesTheMonthForTheStory() {
        assertEquals(Range.MONTH, Range.WEEK.forStory)
        assertEquals(7 * DAY, Period.of(Range.WEEK, now, 0).let { now - it.since })
        assertTrue(StoryTexts.pointsExtra(now - 3 * DAY, now - 30 * DAY, 0).startsWith("Seit 6.12.2026"))
        assertEquals("", StoryTexts.pointsExtra(1, 2, 0))
    }
}
