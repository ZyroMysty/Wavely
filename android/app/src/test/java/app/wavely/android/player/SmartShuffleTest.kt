package app.wavely.android.player

import app.wavely.android.core.model.Track
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartShuffleTest {
    private fun t(artist: String, n: Int) = Track("youtube", "$artist$n", "$n", artist)

    @Test
    fun keepsEverySongAndSpreadsArtists() {
        val list = listOf("A", "B", "C", "D").flatMap { a -> (1..5).map { t(a, it) } }
        repeat(50) { seed ->
            val out = SmartShuffle(random = Random(seed)).order(list, t("A", 9))
            assertEquals(list.toSet(), out.toSet())
            assertEquals(list.size, out.size)
            assertTrue("Künstler direkt hintereinander ($seed)", (listOf(t("A", 9)) + out).zipWithNext().none { (a, b) -> a.artist == b.artist })
        }
    }

    @Test
    fun recentlyHeardComesLast() {
        val list = (1..9).map { t("K$it", 1) }
        val recent = mapOf("youtube:K11" to 0, "youtube:K21" to 1)
        repeat(20) { seed ->
            val out = SmartShuffle(recent, random = Random(seed)).order(list, null)
            assertEquals(listOf("K21", "K11"), out.takeLast(2).map { it.id })
        }
    }

    @Test
    fun oneArtistOnly() = assertEquals(4, SmartShuffle(random = Random(1)).order((1..4).map { t("A", it) }, t("A", 9)).size)
}
