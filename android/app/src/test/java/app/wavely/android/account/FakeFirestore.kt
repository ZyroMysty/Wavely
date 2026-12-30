package app.wavely.android.account

import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.util.TreeMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient

/** Nachgestelltes Firestore im Speicher: lesen, auflisten, einfache Abfragen und Schreiben mit Bedingungen (ohne Regeln) */
class FakeFirestore : AutoCloseable {
    /** Pfad → Inhalt */
    val docs = TreeMap<String, JsonObject>()
    var commits = 0

    /** Antwortet mit diesem Fehler, statt zu arbeiten */
    var failWith: Int? = null

    /** Die nächste Änderung kommt an, aber die Antwort geht verloren */
    var loseAnswer = false

    /** Änderungen an diesen Pfaden ablehnen (wie die Regeln) */
    var refuse: (path: String) -> Boolean = { false }

    private val server = MockWebServer()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = synchronized(docs) { answer(request) }
        }
        server.start()
    }

    fun client() = Firestore(OkHttpClient(), { "token" }, server.url("fs").toString())

    override fun close() = server.close()

    private fun answer(r: RecordedRequest): MockResponse {
        failWith?.let { return MockResponse(it, body = """{"error":{"message":"kaputt"}}""") }
        val path = r.target.substringAfter("/(default)/").substringBefore('?')
        val at = path.removePrefix("documents").trimStart('/')
        return when {
            path == "documents:commit" -> commit(json(r).list("writes")).let { if (loseAnswer) MockResponse(503, body = "{}").also { loseAnswer = false } else it }
            path.endsWith(":runQuery") -> {
                val query = json(r).at("structuredQuery")
                val filter = query.at("where", "fieldFilter")
                val wanted = FirestoreValue.decode(filter.at("value"))
                val parent = path.removeSuffix(":runQuery").removePrefix("documents").trimStart('/')
                val collection = listOf(parent, query.str("from", 0, "collectionId")!!).filter { it.isNotEmpty() }.joinToString("/")
                val found = children(collection).filter { (_, d) ->
                    val value = d[filter.str("field", "fieldPath")]
                    if (filter.str("op") == "ARRAY_CONTAINS") wanted in value.list() else value == wanted
                }
                ok(JsonArray(found.map { (p, d) -> JsonObject(mapOf("document" to doc(p, d))) }))
            }
            at.count { it == '/' } % 2 == 1 -> docs[at]?.let { ok(doc(at, it)) } ?: MockResponse(404, body = "{}")
            else -> ok(JsonObject(mapOf("documents" to JsonArray(children(at).map { (p, d) -> doc(p, d) }))))
        }
    }

    private fun json(r: RecordedRequest) = AppJson.parseToJsonElement(r.body!!.utf8())

    private fun children(collection: String) = docs.entries.filter { it.key.substringBeforeLast('/') == collection }.map { it.key to it.value }

    private fun doc(path: String, data: JsonObject) = buildJsonObject {
        put("name", Firestore.name(path))
        put("fields", FirestoreValue.toFields(data))
    }

    private fun ok(value: JsonElement) = MockResponse(body = value.toString())

    /** Alles oder nichts, wie das Original */
    private fun commit(writes: List<JsonElement>): MockResponse {
        commits++
        val next = HashMap<String, JsonObject?>()
        for (w in writes) {
            val path = (w.str("delete") ?: w.str("update", "name") ?: w.str("transform", "document"))!!.removePrefix(Firestore.name(""))
            if (refuse(path)) return MockResponse(403, body = """{"error":{"message":"Missing or insufficient permissions."}}""")
            val old = if (path in next) next[path] else docs[path]
            val exists = w.str("currentDocument", "exists")
            if (exists != null && exists != (old != null).toString()) {
                return if (exists == "true") MockResponse(404, body = """{"error":{"message":"No document to update"}}""")
                else MockResponse(409, body = """{"error":{"message":"Document already exists"}}""")
            }
            if (w.at("delete") != null) {
                next[path] = null
                continue
            }
            val data = FirestoreValue.fromFields(w.at("update", "fields"))
            var doc = if (w.at("updateMask") == null) data else {
                w.list("updateMask", "fieldPaths").map { p -> p.str()!!.split('.').map { it.trim('`') } }
                    .fold(old ?: JsonObject(emptyMap())) { d, p -> set(d, p, data.at(*p.toTypedArray())) }
            }
            for (t in w.list("updateTransforms")) doc = transform(doc, t)
            next[path] = doc
        }
        next.forEach { (path, d) -> if (d == null) docs -= path else docs[path] = d }
        return MockResponse(body = "{}")
    }

    private fun set(d: JsonObject, path: List<String>, value: JsonElement?): JsonObject = when {
        path.size > 1 -> JsonObject(d + (path[0] to set(d[path[0]] as? JsonObject ?: JsonObject(emptyMap()), path.drop(1), value)))
        value == null -> JsonObject(d - path[0])
        else -> JsonObject(d + (path[0] to value))
    }

    private fun transform(d: JsonObject, t: JsonElement): JsonObject {
        val field = t.str("fieldPath")!!
        val old = d[field]
        fun values(key: String) = t.list(key, "values").map(FirestoreValue::decode)
        val value = when {
            t.at("increment") != null -> JsonPrimitive((old.str()?.toLong() ?: 0) + t.str("increment", "integerValue")!!.toLong())
            t.at("appendMissingElements") != null -> JsonArray(old.list() + values("appendMissingElements").filter { it !in old.list() })
            t.at("removeAllFromArray") != null -> JsonArray(old.list().filter { it !in values("removeAllFromArray") })
            else -> JsonNull
        }
        return JsonObject(d + (field to value))
    }
}
