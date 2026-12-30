package app.wavely.android.feature.together

import app.wavely.android.account.noTestWrites
import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.at
import app.wavely.android.core.fetch
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Firebase Realtime Database über REST wie `native/src/rtdb.rs`: lesen und schreiben mit
 * `?auth=<Token>`, zuhören als Server-Sent-Events. Adressen enthalten das Token: nie protokollieren.
 */
class Rtdb(
    private val http: OkHttpClient,
    private val token: suspend () -> String,
    private val base: String = LIVE,
    /** Nur für den Emulator: Name der Datenbank */
    private val namespace: String? = null,
) {
    /** Firebase meldet sich etwa alle 30 s; kommt 75 s nichts, ist die Verbindung tot */
    private val streaming = http.newBuilder().readTimeout(75, TimeUnit.SECONDS).build()

    suspend fun get(path: String): JsonElement = send(path) { get() }

    suspend fun put(path: String, value: JsonElement): JsonElement = send(path) { put(body(value)) }

    suspend fun patch(path: String, value: JsonObject): JsonElement = send(path) { patch(body(value)) }

    /** Neuer Eintrag mit eindeutigem Schlüssel */
    suspend fun push(path: String, value: JsonElement): String = send(path) { post(body(value)) }.str("name").orEmpty()

    suspend fun delete(path: String) {
        send(path) { delete() }
    }

    private fun body(value: JsonElement) = value.toString().toRequestBody("application/json".toMediaType())

    private suspend fun request(path: String): Request.Builder {
        val url = "${base.trimEnd('/')}/${path.trim('/')}.json".toHttpUrl().newBuilder().addQueryParameter("auth", token())
        namespace?.let { url.addQueryParameter("ns", it) }
        return Request.Builder().url(url.build())
    }

    private suspend fun send(path: String, method: Request.Builder.() -> Request.Builder): JsonElement {
        val request = request(path).method().build()
        if (request.method != "GET") noTestWrites(base == LIVE)
        val r = http.fetch(request)
        if (r.code !in 200..299) throw error(r.code, r.body)
        return runCatching { AppJson.parseToJsonElement(r.body) }.getOrDefault(JsonNull)
    }

    /**
     * Abstand Server-Uhr minus eigene Uhr (ms): einige Male die Serverzeit schreiben lassen, die
     * Messung mit der kürzesten Laufzeit zählt.
     */
    suspend fun serverOffset(uid: String, now: () -> Long): Long {
        val samples = List(4) {
            val sent = now()
            val value = put("clock/$uid", SERVER_TIME)
            val received = now()
            val server = value.millis() ?: get("clock/$uid").millis() ?: throw WavelyException(Cause.SERVICE_DOWN, "Server-Zeit fehlt")
            received - sent to offsetFrom(sent, received, server)
        }
        return bestOffset(samples)!!
    }

    private fun JsonElement.millis() = (this as? JsonPrimitive)?.longOrNull

    /**
     * Einem Knoten zuhören. Bricht die Verbindung ab, wird sie mit wachsender Pause (höchstens 15 s)
     * neu aufgebaut; danach kommt der ganze Stand erneut als [StreamEvent.Put] auf „/“.
     */
    fun listen(path: String): Flow<StreamEvent> = channelFlow {
        var pause = 1L
        while (true) {
            val end = try {
                stream(path) {
                    if (it is StreamEvent.Put) pause = 1
                    trySend(it)
                }
            } catch (e: WavelyException) {
                if (e is Denied) StreamEvent.Denied(e.message.orEmpty()) else StreamEvent.Lost
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                StreamEvent.Lost
            }
            send(end)
            delay((if (end is StreamEvent.Denied) 15 else pause) * 1000)
            pause = (pause * 2).coerceAtMost(15)
        }
    }.buffer(Channel.UNLIMITED)

    /** Eine Verbindung bis zu ihrem Ende */
    private suspend fun stream(path: String, on: (StreamEvent) -> Unit): StreamEvent = coroutineScope {
        val call = streaming.newCall(request(path).header("Accept", "text/event-stream").build())
        // Das Lesen blockiert; beim Verlassen hilft nur, die Anfrage abzubrechen
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw error(r.code, r.body.string())
                    on(StreamEvent.Connected)
                    val source = r.body.source()
                    val parser = SseParser()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        val event = parser.line(line)?.let { (name, data) -> StreamEvent.parse(name, data) } ?: continue
                        if (event is StreamEvent.Denied || event == StreamEvent.Lost) return@withContext event
                        on(event)
                    }
                    StreamEvent.Lost
                }
            }
        } finally {
            watcher.cancel()
        }
    }

    /** Die Firebase-Regeln erlauben es nicht (oder der Raum ist weg) */
    class Denied : WavelyException(Cause.OTHER, "Firebase verweigert den Zugriff")

    private fun error(code: Int, body: String): WavelyException {
        if (code == 401 || code == 403) return Denied()
        val detail = runCatching { AppJson.parseToJsonElement(body) }.getOrNull().str("error")
        return WavelyException(if (code == 429 || code >= 500 || code == 404 || code == 423) Cause.SERVICE_DOWN else Cause.OTHER, "Realtime Database: ${detail ?: "Fehler $code"}")
    }

    companion object {
        private const val LIVE = "https://wavely-cf217-default-rtdb.europe-west1.firebasedatabase.app"

        /** Platzhalter: Der Server setzt seine Uhrzeit ein */
        val SERVER_TIME = JsonObject(mapOf(".sv" to JsonPrimitive("timestamp")))

        /** Serverzeit gegen die Mitte zwischen Senden und Empfangen */
        fun offsetFrom(sent: Long, received: Long, server: Long): Long = server - (sent + received) / 2

        /** [samples]: Laufzeit und Abstand */
        fun bestOffset(samples: List<Pair<Long, Long>>): Long? = samples.minByOrNull { it.first }?.second
    }
}

sealed interface StreamEvent {
    /** Verbunden; gleich folgt der ganze Stand */
    data object Connected : StreamEvent

    data class Put(val path: String, val data: JsonElement) : StreamEvent

    /** Nur die genannten Kinder ändern sich */
    data class Patch(val path: String, val data: JsonElement) : StreamEvent

    /** Verbindung weg, wird neu aufgebaut */
    data object Lost : StreamEvent

    /** Zugriff verweigert */
    data class Denied(val message: String) : StreamEvent

    companion object {
        /** `null` bei keep-alive und Unbekanntem */
        fun parse(event: String, data: String): StreamEvent? = when (event) {
            "put", "patch" -> runCatching { AppJson.parseToJsonElement(data) }.getOrNull()?.let { v ->
                val path = v.str("path") ?: "/"
                val content = v.at("data") ?: JsonNull
                if (event == "put") Put(path, content) else Patch(path, content)
            }
            "cancel" -> Denied(data.trim('"'))
            // Das Token ist abgelaufen: mit einem neuen verbinden
            "auth_revoked" -> Lost
            else -> null
        }
    }
}

/** Setzt Zeilen zu Ereignissen zusammen (`event:` und `data:`, dann eine Leerzeile) */
class SseParser {
    private var event = ""
    private var data: String? = null

    /** Fertiges Ereignis (Name, Inhalt), wenn [line] eins abschließt */
    fun line(line: String): Pair<String, String>? {
        when {
            line.startsWith("event:") -> event = line.removePrefix("event:").trim()
            line.startsWith("data:") -> data = listOfNotNull(data, line.removePrefix("data:").removePrefix(" ")).joinToString("\n")
            line.isEmpty() && (event.isNotEmpty() || data != null) -> {
                val done = event to data.orEmpty()
                event = ""
                data = null
                return done
            }
        }
        return null
    }
}

// --- Lokale Kopie eines Knotens ----------------------------------------------------------

/** Ereignis auf die lokale Kopie anwenden; `null`-Werte löschen, leere Knoten gibt es nicht */
fun JsonElement.apply(event: StreamEvent): JsonElement = when (event) {
    is StreamEvent.Put -> with(segments(event.path), event.data)
    is StreamEvent.Patch -> (event.data as? JsonObject).orEmpty().entries.fold(this) { tree, (key, value) ->
        tree.with(segments(event.path) + segments(key), value)
    }
    else -> this
}

internal fun segments(path: String) = path.split('/').filter { it.isNotEmpty() }

private fun JsonElement.with(path: List<String>, data: JsonElement): JsonElement {
    val first = path.firstOrNull() ?: return data
    // Listen speichert die Datenbank als Objekte mit Zahlen als Schlüsseln
    val children: Map<String, JsonElement> = when (this) {
        is JsonObject -> this
        is JsonArray -> withIndex().filter { it.value != JsonNull }.associate { "${it.index}" to it.value }
        else -> emptyMap()
    }
    val child = (children[first] ?: JsonNull).with(path.drop(1), data)
    val empty = child == JsonNull || (child is JsonObject && child.isEmpty())
    val next = if (empty) children - first else children + (first to child)
    return if (next.isEmpty()) JsonNull else JsonObject(next)
}

/** Liste aus der Datenbank: Array oder Objekt mit Zahlen als Schlüsseln */
fun JsonElement?.asList(): List<JsonElement> = when (this) {
    is JsonArray -> filter { it != JsonNull }
    is JsonObject -> entries.mapNotNull { (k, v) -> k.toLongOrNull()?.let { it to v } }.sortedBy { it.first }.map { it.second }
    else -> emptyList()
}
