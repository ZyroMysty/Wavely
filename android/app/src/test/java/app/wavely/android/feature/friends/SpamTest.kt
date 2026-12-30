package app.wavely.android.feature.friends

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dieselben Fälle wie in `native/src/spam.rs` */
class SpamTest {
    private val minute = 60_000L

    @Test
    fun songsPerMinute() {
        val l = Spam.Limiter()
        for (i in 0L..2) {
            assertEquals(0, l.wait("a", "song", 1000 + i))
            l.record("a", "song", 1000 + i)
        }
        assertEquals(minute - 1000, l.wait("a", "song", 2000))
        // Playlists zählen mit, andere Personen nicht
        assertTrue(l.wait("a", "playlist", 2000) > 0)
        assertTrue(l.wait("a", "shared", 2000) > 0)
        assertEquals(0, l.wait("b", "song", 2000))
        assertEquals(0, l.wait("a", "song", 1000 + minute))
        // Überlebt einen Neustart
        assertTrue(Spam.Limiter(l.sent).wait("a", "song", 2000) > 0)
    }

    @Test
    fun invites() {
        val l = Spam.Limiter()
        l.record("a", "invite", 0)
        assertTrue(l.wait("a", "invite", minute) > 0)
        assertEquals(0, l.wait("a", "song", minute))
        assertEquals(0, l.wait("a", "invite", 2 * minute))
    }

    @Test
    fun hourlyLimit() {
        val l = Spam.Limiter()
        for (i in 0L until 15) {
            assertEquals("Song $i", 0, l.wait("a", "song", i * 2 * minute))
            l.record("a", "song", i * 2 * minute)
        }
        assertTrue(l.wait("a", "song", 30 * minute) > 0)
        assertEquals(0, l.wait("a", "song", Spam.HOUR))
    }

    @Test
    fun totalLimit() {
        val l = Spam.Limiter()
        for (i in 0L until 40) l.record("f$i", "song", i * 1000)
        assertTrue(l.wait("neu", "song", 50_000) > 0)
    }

    @Test
    fun incoming() {
        fun m(id: String, from: String, kind: String, at: Long) = Message(id, kind, from, at = at)
        val spam = Spam.filterIncoming(
            listOf(
                m("1", "x", "song", 0), m("2", "x", "song", 1000), m("3", "x", "song", 2000), m("4", "x", "song", 3000), m("5", "y", "song", 3000),
                m("6", "x", "invite", 0), m("7", "x", "invite", 10_000), m("8", "x", "request", 0), m("9", "x", "song", minute + 500),
            ),
        )
        assertEquals(setOf("4", "7"), spam)
    }

    @Test
    fun texts() {
        assertEquals("1 s", Spam.waitText(1))
        assertEquals("40 s", Spam.waitText(40_000))
        assertEquals("2 min", Spam.waitText(61_000))
    }
}
