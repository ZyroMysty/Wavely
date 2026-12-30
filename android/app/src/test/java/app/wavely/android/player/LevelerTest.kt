package app.wavely.android.player

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelerTest {
    private val rate = 48_000
    private val saved = mutableMapOf<String, Float>()
    private val leveler = Leveler(saved::get) { song, lufs -> saved[song] = lufs }.apply { configure(2, rate) }

    /** Sinuston mit [db] dBFS */
    private fun tone(db: Double, seconds: Double) = ByteBuffer.allocate((rate * seconds).toInt() * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        val a = 10.0.pow(db / 20) * 32767
        for (i in 0 until (rate * seconds).toInt()) repeat(2) { putShort((a * sin(2 * PI * 997 * i / rate)).toInt().toShort()) }
        flip()
    }

    private fun run(input: ByteBuffer): ShortArray {
        val out = ByteBuffer.allocate(input.remaining()).order(ByteOrder.LITTLE_ENDIAN)
        leveler.process(input, out)
        out.flip()
        return ShortArray(out.remaining() / 2) { out.short }
    }

    private fun peakDb(samples: List<Short>) = 20 * log10(samples.maxOf { abs(it.toInt()) } / 32768.0)

    @Test
    fun measuresLoudness() {
        // 997 Hz auf beiden Kanälen: LUFS = dBFS (EBU Tech 3341)
        val meter = LoudnessMeter(2, rate)
        val t = tone(-23.0, 5.0)
        while (t.hasRemaining()) {
            repeat(2) { meter.add(it, t.short / 32768f) }
            meter.endFrame()
        }
        assertEquals(-23f, meter.integrated()!!, 0.5f)
        assertEquals(12, meter.blocks)
    }

    @Test
    fun offLeavesTheSoundAlone() {
        val t = tone(-3.0, 0.1)
        val before = ShortArray(t.remaining() / 2) { t.getShort(it * 2) }
        leveler.play("a", 0)
        assertArrayEquals(before, run(t))
    }

    @Test
    fun knownSongsStartRight() {
        saved["leise"] = -18f
        saved["laut"] = -6f
        leveler.enabled = true
        leveler.play("leise", 0)
        assertEquals(-14.0, peakDb(run(tone(-18.0, 0.2)).toList()), 0.2)
        leveler.play("laut", 1)
        assertEquals(-14.0, peakDb(run(tone(-6.0, 0.2)).toList()), 0.2)
    }

    @Test
    fun boostNeverClips() {
        saved["a"] = -30f
        leveler.enabled = true
        leveler.play("a", 0)
        val out = run(tone(-1.0, 0.5))
        assertTrue(out.all { abs(it.toInt()) <= 32768 * 0.981 })
    }

    @Test
    fun unknownSongsAreMeasuredAndRemembered() {
        leveler.enabled = true
        leveler.play("neu", 0)
        val out = run(tone(-20.0, 31.0))
        assertEquals(-24.0, peakDb(out.take(2000)), 0.3)
        assertEquals(-14.0, peakDb(out.takeLast(2000)), 0.3)
        assertTrue(saved.isEmpty())
        leveler.play("neu", 99)
        assertEquals(-20f, saved["neu"]!!, 0.5f)
        // Zu kurz gehört: nicht merken
        leveler.play("kurz", 100)
        run(tone(-20.0, 5.0))
        leveler.play(null, 200)
        assertEquals(setOf("neu"), saved.keys)
    }
}
