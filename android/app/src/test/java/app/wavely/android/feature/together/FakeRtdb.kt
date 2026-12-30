package app.wavely.android.feature.together

import app.wavely.android.core.at
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.Headers.Companion.headersOf
import okio.BufferedSink

/** Nachgestellte Realtime Database mit Streams. Prüft keine Regeln (dafür: [rtdbUrl]). */
class FakeRtdb : Dispatcher() {
    private val server = MockWebServer().also { it.dispatcher = this }
    private val keys = AtomicInteger()
    private val streams = CopyOnWriteArrayList<Stream>()

    @Volatile
    var tree: JsonElement = JsonNull
        private set

    /** Kein Internet: Anfragen scheitern, Streams brechen ab */
    @Volatile
    var offline: (uid: String) -> Boolean = { false }

    fun start(): String {
        server.start()
        return server.url("/").toString()
    }

    fun stop() {
        streams.forEach { it.events.put("" to "") }
        server.close()
    }

    fun cut() = streams.filter { offline(it.token) }.forEach { it.events.put("" to "") }

    private class Stream(val path: List<String>, val token: String) : MockResponseBody {
        val events = LinkedBlockingQueue<Pair<String, String>>()
        override val contentLength = -1L
        override fun writeTo(sink: BufferedSink) {
            while (true) {
                val (event, data) = events.poll(20, TimeUnit.SECONDS) ?: ("keep-alive" to "null")
                if (event.isEmpty()) return
                sink.writeUtf8("event: $event\ndata: $data\n\n").flush()
            }
        }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = segments(request.url.encodedPath.removeSuffix(".json"))
        val token = request.url.queryParameter("auth").orEmpty()
        if (offline(token)) return MockResponse(503, body = "{}")
        val body = request.body?.utf8()?.ifEmpty { null }?.let(AppJson::parseToJsonElement)
        // Etwas Laufzeit wie im echten Netz
        Thread.sleep(15L + (Math.random() * 25).toLong())
        synchronized(this) {
            return when (request.method) {
                "GET" -> if (request.headers["Accept"] == "text/event-stream") {
                    val stream = Stream(path, token)
                    streams += stream
                    stream.events.put("put" to event("/", read(path)))
                    MockResponse.Builder().headers(headersOf("Content-Type", "text/event-stream")).body(stream).onResponseEnd(SocketEffect.CloseSocket()).build()
                } else MockResponse(200, body = read(path).toString())
                "PUT" -> stamp(body!!).let {
                    write(path, it, "put")
                    MockResponse(200, body = it.toString())
                }
                "PATCH" -> {
                    write(path, stamp(body!!), "patch")
                    MockResponse(200, body = body.toString())
                }
                "POST" -> {
                    val name = "-k${keys.incrementAndGet()}"
                    write(path + name, stamp(body!!), "put")
                    MockResponse(200, body = """{"name":"$name"}""")
                }
                else -> {
                    write(path, JsonNull, "put")
                    MockResponse(200, body = "null")
                }
            }
        }
    }

    private fun read(path: List<String>) = tree.at(*path.toTypedArray()) ?: JsonNull

    private fun stamp(v: JsonElement): JsonElement = when {
        v is JsonObject && v.str(".sv") == "timestamp" -> JsonPrimitive(System.currentTimeMillis())
        v is JsonObject -> JsonObject(v.mapValues { stamp(it.value) }.filterValues { it != JsonNull })
        else -> v
    }

    private fun write(path: List<String>, value: JsonElement, kind: String) {
        val at = "/" + path.joinToString("/")
        tree = tree.apply(if (kind == "put") StreamEvent.Put(at, value) else StreamEvent.Patch(at, value))
        for (s in streams) {
            if (path.size >= s.path.size && path.take(s.path.size) == s.path) s.events.put(kind to event("/" + path.drop(s.path.size).joinToString("/"), value))
            else if (s.path.take(path.size) == path) s.events.put("put" to event("/", read(s.path)))
        }
    }

    private fun event(path: String, data: JsonElement) = buildJsonObject {
        put("path", path)
        put("data", data)
    }.toString()
}

/** Adresse des Database-Emulators mit den echten Regeln, z. B. `http://127.0.0.1:9189`; ohne wird nachgestellt */
val rtdbUrl: String? = System.getenv("WAVELY_TEST_RTDB")
