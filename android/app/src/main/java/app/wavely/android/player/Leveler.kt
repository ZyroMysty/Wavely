package app.wavely.android.player

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Ziel-Lautheit (ähnlich Spotify/YouTube) und wie weit angeglichen wird, wie in `native/src/audio/dsp.rs` */
private const val TARGET_LUFS = -14f
private const val MAX_BOOST_DB = 6f
private const val MAX_CUT_DB = -14f

/** Annahme, solange ein Song noch nicht gemessen ist */
private const val DEFAULT_LUFS = -10f

/** Blöcke zu 400 ms, ab denen eine Messung gespeichert wird (30 Sekunden) */
private const val ENOUGH_BLOCKS = 75

internal fun levelGain(lufs: Float?): Float = 10f.pow((TARGET_LUFS - (lufs ?: DEFAULT_LUFS)).coerceIn(MAX_CUT_DB, MAX_BOOST_DB) / 20)

/** Filter zweiter Ordnung nach dem „Audio EQ Cookbook“, ein Zustand je Kanal */
private class Biquad(channels: Int, private val b0: Float, private val b1: Float, private val b2: Float, private val a1: Float, private val a2: Float) {
    private val state = FloatArray(channels * 4)

    fun run(channel: Int, x: Float): Float {
        val s = channel * 4
        val y = b0 * x + b1 * state[s] + b2 * state[s + 1] - a1 * state[s + 2] - a2 * state[s + 3]
        state[s + 1] = state[s]
        state[s] = x
        state[s + 3] = state[s + 2]
        state[s + 2] = y
        return y
    }

    companion object {
        fun highPass(channels: Int, rate: Int, freq: Double, q: Double): Biquad {
            val w = 2 * PI * freq / rate
            val alpha = sin(w) / (2 * q)
            val c = cos(w)
            return of(channels, (1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
        }

        fun highShelf(channels: Int, rate: Int, freq: Double, q: Double, db: Double): Biquad {
            val a = 10.0.pow(db / 40)
            val w = 2 * PI * freq / rate
            val c = cos(w)
            val s = 2 * sqrt(a) * sin(w) / (2 * q)
            return of(
                channels,
                a * ((a + 1) + (a - 1) * c + s), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - s),
                (a + 1) - (a - 1) * c + s, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - s,
            )
        }

        private fun of(channels: Int, b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
            Biquad(channels, (b0 / a0).toFloat(), (b1 / a0).toFloat(), (b2 / a0).toFloat(), (a1 / a0).toFloat(), (a2 / a0).toFloat())
    }
}

/** Lautheit nach EBU R128 (K-Filter, 400-ms-Blöcke) */
class LoudnessMeter(private val channels: Int, rate: Int) {
    private val pass = Biquad.highPass(channels, rate, 38.0, 0.5)
    private val shelf = Biquad.highShelf(channels, rate, 1500.0, 0.707, 4.0)
    private val blockFrames = rate * 400 / 1000
    private var sum = 0.0
    private var frames = 0
    private val list = ArrayList<Double>()
    val blocks get() = list.size

    fun add(channel: Int, x: Float) {
        val y = shelf.run(channel, pass.run(channel, x))
        sum += (y * y).toDouble()
    }

    /** Nach jedem Frame; `true`, wenn damit ein Block fertig ist */
    fun endFrame(): Boolean {
        if (++frames < blockFrames) return false
        list += sum / frames
        sum = 0.0
        frames = 0
        return true
    }

    /** Leise Stellen zählen nicht (absolute Schwelle −70, relative −10 LU) */
    fun integrated(): Float? {
        fun loud(ms: Double) = -0.691 + 10 * log10(ms)
        val heard = list.filter { loud(it) > -70 }.ifEmpty { return null }
        val limit = loud(heard.average()) - 10
        return loud(heard.filter { loud(it) > limit }.average()).toFloat()
    }
}

/**
 * Gleicht die Lautstärke der Songs an. Bekannte Songs starten gleich richtig, neue werden beim
 * Hören gemessen und langsam nachgeregelt. Läuft im Wiedergabe-Thread.
 */
class Leveler(private val known: (song: String) -> Float?, private val measured: (song: String, lufs: Float) -> Unit) {
    @Volatile
    var enabled = false

    private var song: String? = null
    private var start: Long? = null
    private var stored: Float? = null
    private var meter: LoudnessMeter? = null
    private var channels = 0
    private var rate = 0
    private var target = 1f
    private var gain = 1f
    /** Begrenzer gegen Übersteuern beim Anheben */
    private var limit = 1f

    /** Ab jetzt kommen Daten von [song]; [start] unterscheidet dieselben Songs hintereinander */
    fun play(song: String?, start: Long) {
        if (song == this.song && start == this.start) return
        finish()
        this.song = song
        this.start = start
        stored = song?.let(known)
        target = if (enabled) levelGain(stored) else 1f
        gain = target
    }

    fun configure(channels: Int, rate: Int) {
        if (channels == this.channels && rate == this.rate) return
        meter = null
        this.channels = channels
        this.rate = rate
    }

    private fun finish() {
        val m = meter ?: return
        meter = null
        if (m.blocks >= ENOUGH_BLOCKS) m.integrated()?.let { lufs -> song?.let { measured(it, Math.round(lufs * 10) / 10f) } }
    }

    /** 16-Bit-Töne aus [input] angeglichen nach [output] */
    fun process(input: ByteBuffer, output: ByteBuffer) {
        if (!enabled) {
            meter = null
            target = 1f
            if (gain == 1f && limit == 1f) {
                output.put(input)
                return
            }
        } else if (stored == null && meter == null) {
            meter = LoudnessMeter(channels, rate)
            target = levelGain(null)
        } else if (stored != null) {
            target = levelGain(stored)
        }
        val m = meter
        val frame = FloatArray(channels)
        while (input.remaining() >= channels * 2) {
            var peak = 0f
            for (c in 0 until channels) {
                frame[c] = input.short / 32768f
                m?.add(c, frame[c])
                peak = maxOf(peak, abs(frame[c]))
            }
            if (m?.endFrame() == true && m.blocks >= 8 && m.blocks % 5 == 0) target = levelGain(m.integrated())
            // Weich auf das Ziel zugehen (~1 s)
            gain += (target - gain) * SMOOTH
            if (abs(target - gain) < 0.0005f) gain = target
            peak *= gain
            limit = if (peak * limit > CEILING) CEILING / peak else minOf(1f, limit + SMOOTH)
            for (x in frame) output.putShort((x * gain * limit * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        }
    }

    private companion object {
        const val SMOOTH = 0.00002f
        const val CEILING = 0.98f
    }
}
