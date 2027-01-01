package app.wavely.android.player

import app.wavely.android.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayQueueTest {
    private fun t(id: String) = Track("youtube", id, id)
    private fun list(s: String) = s.map { t("$it") }
    private fun PlayQueue.text() = tracks.joinToString("") { it.id }
    /** Statt Zufall: rückwärts */
    private val reversed = { l: List<Track>, _: Track -> l.reversed() }
    private fun queue(s: String, at: Int = 0) = PlayQueue().start(list(s), at, reversed)

    @Test
    fun nextAndRepeat() {
        assertEquals(1, queue("abc").nextIndex())
        assertNull(queue("abc", 2).nextIndex())
        assertEquals(0, queue("abc", 2).copy(repeat = Repeat.ALL).nextIndex())
        assertNull(PlayQueue().nextIndex())
        assertEquals("bc", queue("abc").upcoming().joinToString("") { it.id })
        assertEquals("ab", queue("abc", 2).copy(repeat = Repeat.ALL).upcoming().joinToString("") { it.id })
        assertTrue(queue("a").copy(repeat = Repeat.ALL).upcoming().isEmpty())
        assertEquals(listOf(Repeat.ALL, Repeat.ONE, Repeat.OFF), listOf(Repeat.OFF, Repeat.ALL, Repeat.ONE).map { it.next })
    }

    @Test
    fun shuffleKeepsTheSongAndRestoresTheOrder() {
        val on = queue("abcd", 1).toggleShuffle(reversed)
        assertEquals("bdca", on.text())
        assertEquals("b", on.current?.id)
        val added = on.copy(index = 1).add(list("x"), next = true)
        assertEquals("bdxca", added.text())
        val off = added.toggleShuffle(reversed)
        assertEquals("abcdx", off.text())
        assertEquals("d", off.current?.id)
        assertEquals("cdba", PlayQueue(shuffle = true).start(list("abcd"), 2, reversed).text())
    }

    @Test
    fun addGoesBeforeAutoplay() {
        val q = queue("ab").extend(list("bcd"))
        assertEquals("abcd", q.text())
        assertEquals(2, q.autoFrom)
        val later = q.add(list("x"), next = false)
        assertEquals("abxcd", later.text())
        assertEquals(3, later.autoFrom)
        assertEquals("axbcd", q.add(list("x"), next = true).text())
        // Schon mitten in den Vorschlägen: nicht vor den laufenden Song
        assertEquals("abcxd", q.copy(index = 2).add(list("x"), next = false).text())
        assertEquals("x", PlayQueue().add(list("x"), next = false).current?.id)
    }

    @Test
    fun followsThePlaylist() {
        fun add(id: String, prev: String, last: Boolean) = PlaylistAdd(list(id).single(), list(prev).single(), last)
        val first = { _: Int -> 0 }
        // Hinten angehängt: vor die Vorschläge, nicht doppelt
        val q = queue("abc").extend(list("xy")).follow(add("n", "c", true), first)
        assertEquals("abcnxy", q.text())
        assertEquals(4, q.autoFrom)
        assertEquals(q, q.follow(add("n", "c", true), first))
        // Laufen schon Vorschläge: gleich als Nächstes, und nicht noch einmal als Vorschlag
        val auto = queue("ab").extend(list("xyz")).copy(index = 2)
        assertEquals("abxzy", auto.follow(add("z", "b", true), first).text())
        assertEquals(auto, auto.follow(add("x", "b", true), first))
        // Mitten hinein, vor den laufenden Song
        val middle = queue("abc", 2).follow(add("n", "a", false), first)
        assertEquals("anbc", middle.text())
        assertEquals("c", middle.current?.id)
        // Zufall: irgendwo nach dem laufenden Song, ohne Zufall wieder an der richtigen Stelle
        val mixed = queue("cab", 1).copy(shuffle = true, original = list("abc"))
        for ((k, want) in listOf("canb", "cabn").withIndex()) {
            val next = mixed.follow(add("n", "a", false)) { n -> assertEquals(2, n); k }
            assertEquals(want, next.text())
            assertEquals("anbc", next.toggleShuffle(reversed).text())
        }
        assertEquals(PlayQueue(), PlayQueue().follow(add("n", "a", true), first))
    }

    @Test
    fun moveAndRemoveKeepTheCurrentSong() {
        val q = queue("abcd", 1)
        for (from in 0..3) for (to in 0..3) assertEquals("b", q.move(from, to).current?.id)
        assertEquals("bcda", q.move(0, 3).text())
        assertEquals("acd".length, q.remove(0).tracks.size)
        for (at in listOf(0, 2, 3)) assertEquals("b", q.remove(at).current?.id)
        assertEquals(q, q.remove(1))
        assertEquals(q, q.move(0, 9))
        assertEquals("b", q.clear().text())
    }

    @Test
    fun resumeKeepsAWindowAroundTheSong() {
        val many = (0 until 1000).map { t("$it") }
        val r = Resume.of(PlayQueue().start(many, 500, reversed), 61.9)
        assertEquals(300, r.queue.size)
        assertEquals("500", r.toQueue().current?.id)
        assertEquals(61.0, r.position, 0.0)
        assertNull(Resume().toQueue().current)
    }

    @Test
    fun givesUpAfterThreeErrors() {
        val e = ErrorStreak()
        assertEquals(ErrorStreak.Next.SKIP, e.failed(maySkip = true, hasNext = true))
        assertEquals(ErrorStreak.Next.SKIP, e.failed(maySkip = true, hasNext = true))
        assertEquals(ErrorStreak.Next.GIVE_UP, e.failed(maySkip = true, hasNext = true))
        assertEquals(ErrorStreak.Next.STAY, e.failed(maySkip = false, hasNext = true))
        e.reset()
        assertEquals(ErrorStreak.Next.STAY, e.failed(maySkip = true, hasNext = false))
    }
}
