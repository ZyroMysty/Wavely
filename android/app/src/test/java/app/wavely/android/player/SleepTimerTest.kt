package app.wavely.android.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {
    private var paused = 0
    private var volume = 1f
    private var stopAtEnd = false

    private fun timer(scope: kotlinx.coroutines.test.TestScope) =
        SleepTimer(scope.backgroundScope, { paused++ }, { volume = it }, { stopAtEnd = it }, { scope.currentTime })

    @Test
    fun fadesOutAndPauses() = runTest {
        val t = timer(this)
        t.minutes(5)
        runCurrent()
        assertEquals(SleepTimer.State.Minutes(5), t.state.value)
        advanceTimeBy(61_000)
        assertEquals(SleepTimer.State.Minutes(4), t.state.value)
        advanceTimeBy(5 * 60_000L - 61_000 - 4000)
        assertTrue(volume in 0.4f..0.6f && paused == 0)
        advanceTimeBy(5000)
        assertEquals(1, paused)
        assertEquals(1f, volume)
        assertEquals(SleepTimer.State.Off, t.state.value)
    }

    @Test
    fun switchingOffWhileFadingRestoresTheVolume() = runTest {
        val t = timer(this)
        t.minutes(5)
        advanceTimeBy(5 * 60_000L - 2000)
        assertTrue(volume < 0.5f)
        t.off()
        advanceTimeBy(60_000)
        assertEquals(1f, volume)
        assertEquals(0, paused)
    }

    @Test
    fun endOfSongAppliesOnce() = runTest {
        val t = timer(this)
        t.endOfSong()
        assertTrue(stopAtEnd)
        t.songEnded()
        assertTrue(!stopAtEnd)
        assertEquals(SleepTimer.State.Off, t.state.value)
    }
}
