package app.wavely.android.player

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.youtube.YtStream
import java.io.ByteArrayOutputStream
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class ChunkedStreamTest {
    private val server = MockWebServer()
    private val data = ByteArray((ChunkedStream.CHUNK * 2.5).toInt()) { (it * 31 % 251).toByte() }
    private val refreshes = mutableListOf<Boolean>()
    /** Antwort auf die n-te Anfrage; `null` = normal */
    private var special: (Int) -> MockResponse? = { null }
    private var count = 0

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                special(count++)?.let { return it }
                val (a, b) = request.headers["Range"]!!.removePrefix("bytes=").split("-").map(String::toInt)
                if (a >= data.size) return MockResponse(416)
                val end = minOf(b + 1, data.size)
                return part(a, end)
            }
        }
        server.start()
    }

    private fun part(a: Int, end: Int) = MockResponse.Builder().code(206).addHeader("Content-Range", "bytes $a-${end - 1}/${data.size}")
        .body(Buffer().write(data, a, end - a)).build()

    @After
    fun stop() = server.close()

    private fun stream() = ChunkedStream(OkHttpClient()) { refresh ->
        refreshes += refresh
        YtStream(server.url("/a").toString(), "audio/webm", 128, 0)
    }

    private fun ChunkedStream.all(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(10_000)
        while (true) {
            val n = read(buffer, 0, buffer.size)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
        }
    }

    @Test
    fun readsInChunks() {
        val s = stream()
        assertEquals(data.size.toLong(), s.open(0))
        assertArrayEquals(data, s.all())
        assertEquals(3, count)
        val from = 700_000
        assertEquals((data.size - from).toLong(), s.open(from.toLong()))
        assertArrayEquals(data.copyOfRange(from, data.size), s.all())
    }

    @Test
    fun refusedAddressIsRenewed() {
        special = { if (it < 2) MockResponse(403) else null }
        val s = stream()
        s.open(0)
        assertEquals(listOf(false, true, true), refreshes)
        assertArrayEquals(data, s.all())
    }

    @Test
    fun givesUpWhenAlwaysRefused() {
        special = { MockResponse(403) }
        assertEquals(Cause.REFUSED, assertThrows(WavelyException::class.java) { stream().open(0) }.reason)
        assertEquals(3, count)
    }

    @Test
    fun continuesAfterADroppedConnection() {
        special = {
            if (it == 1) part(ChunkedStream.CHUNK.toInt(), ChunkedStream.CHUNK.toInt() * 2).newBuilder().onResponseBody(SocketEffect.ShutdownConnection).build() else null
        }
        val s = stream()
        s.open(0)
        assertArrayEquals(data, s.all())
    }

    @Test
    fun behindTheEnd() {
        val s = stream()
        assertEquals(0, s.open(data.size + 5L))
        assertEquals(-1, s.read(ByteArray(10), 0, 10))
    }
}
