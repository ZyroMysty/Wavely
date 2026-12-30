package app.wavely.android.feature.sync

import app.wavely.android.account.Firestore
import app.wavely.android.account.FirestoreValue
import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.time.Instant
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

/**
 * Nachgestellter Server für die Tests: Anmeldung und der Teil von Firestore, den der Abgleich benutzt
 * (Masken, Bedingungen, Serverzeit, Listen ergänzen, Abfragen nach Zeit). Das Kennwort ist egal, die
 * E-Mail-Adresse ist das Konto.
 */
class FakeFirestore(port: Int = 0) : Dispatcher() {
    private val server = MockWebServer().apply { dispatcher = this@FakeFirestore; start(port) }
    val url get() = server.url("").toString().trimEnd('/')

    /** Pfad → Felder im Firestore-Format */
    val docs = sortedMapOf<String, JsonObject>()
    var now: Instant = Instant.now()
    var offline = false

    /** Ein schnelleres Gerät: Dieses Dokument entsteht genau dann, wenn jemand es anlegen will */
    var onCreate: Pair<String, JsonObject>? = null
    var writes = 0
    var reads = 0

    fun stop() = server.close()

    fun data(path: String): JsonObject? = docs[path]?.let(FirestoreValue::fromFields)
    fun put(path: String, data: JsonObject, vararg serverTime: String) {
        now = now.plusMillis(7)
        docs[path] = JsonObject(FirestoreValue.toFields(data) + serverTime.associateWith { time() })
    }

    fun ids(collection: String) = docs.keys.filter { it.substringBeforeLast('/') == collection }.map { it.substringAfterLast('/') }

    private fun time() = buildJsonObject { put("timestampValue", now.toString()) }

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        if (offline) return MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.ShutdownConnection).build()
        val path = request.url.encodedPath
        val body = request.body?.utf8().orEmpty()
        now = now.plusMillis(13)
        val base = "/fs/${Firestore.name("")}"
        return when {
            path.startsWith("/id/") -> AppJson.parseToJsonElement(body).str("email").orEmpty().let { mail ->
                val uid = mail.substringBefore('@')
                answer("""{"localId":"$uid","email":"$mail","displayName":"$uid","idToken":"$uid","refreshToken":"$uid"}""")
            }
            path.startsWith("/token") -> body.substringAfter("refresh_token=").substringAfter("refresh_token=").let { answer("""{"id_token":"$it","refresh_token":"$it"}""") }
            path == base.trimEnd('/') + ":commit" -> commit(AppJson.parseToJsonElement(body))
            path.endsWith(":runQuery") -> query(path.removePrefix(base).removeSuffix(":runQuery"), AppJson.parseToJsonElement(body).at("structuredQuery")!!)
            request.method == "GET" -> {
                reads++
                docs[path.removePrefix(base)]?.let { answer(doc(path.removePrefix(base), it).toString()) } ?: error(404, "nicht da")
            }
            else -> error(400, "unbekannt: $path")
        }
    }

    private fun answer(body: String) = MockResponse(200, body = body)
    private fun error(code: Int, text: String) = MockResponse(code, body = """{"error":{"message":"$text"}}""")
    private fun doc(path: String, fields: JsonObject) = buildJsonObject {
        put("name", Firestore.name(path))
        put("fields", fields)
    }

    private fun query(parent: String, q: JsonElement): MockResponse {
        val collection = "$parent/${q.str("from", 0, "collectionId")}"
        val order = q.str("orderBy", 0, "field", "fieldPath")!!
        fun millis(fields: JsonObject) = fields.str(order, "timestampValue")?.let(Instant::parse)
        val after = q.str("where", "fieldFilter", "value", "timestampValue")?.let(Instant::parse)
        val orEqual = q.str("where", "fieldFilter", "op") == "GREATER_THAN_OR_EQUAL"
        val found = docs.entries.filter { (path, fields) ->
            val at = millis(fields)
            path.substringBeforeLast('/') == collection && at != null && (after == null || at > after || (orEqual && at == after))
        }.sortedBy { millis(it.value) }.take(q.str("limit")!!.toInt())
        reads += found.size
        // Ohne Treffer kommt eine Antwort ohne Dokument
        return answer(JsonArray(found.map { (path, fields) -> buildJsonObject { put("document", doc(path, fields)) } }.ifEmpty { listOf(buildJsonObject { put("readTime", "x") }) }).toString())
    }

    private fun commit(body: JsonElement): MockResponse {
        val list = body.list("writes")
        onCreate?.takeIf { (path, _) -> list.any { it.str("update", "name") == Firestore.name(path) } }?.let { (path, data) ->
            onCreate = null
            put(path, data, "syncedAt")
        }
        check(list.size <= 500)
        // Alles oder nichts
        val next = HashMap<String, JsonObject?>()
        fun current(path: String) = if (path in next) next[path] else docs[path]
        for (w in list) {
            w.str("delete")?.let {
                next[it.removePrefix(Firestore.name(""))] = null
                continue
            }
            val path = w.str("update", "name")!!.removePrefix(Firestore.name(""))
            check(path.split('/').size % 2 == 0) { path }
            val old = current(path)
            val exists = w.str("currentDocument", "exists")
            if (exists != null && exists.toBoolean() != (old != null)) return error(if (old != null) 409 else 404, "Bedingung")
            val fields = w.at("update", "fields") as? JsonObject ?: JsonObject(emptyMap())
            var result = if (w.at("updateMask") == null) fields else w.list("updateMask", "fieldPaths").fold(old ?: JsonObject(emptyMap())) { d, p ->
                val names = names(p.str()!!)
                set(d, names, find(fields, names))
            }
            for (t in w.list("updateTransforms")) {
                val names = names(t.str("fieldPath")!!)
                val value = if (t.str("setToServerValue") != null) time() else {
                    val have = find(result, names).list("arrayValue", "values")
                    buildJsonObject { put("arrayValue", buildJsonObject { put("values", JsonArray((have + t.list("appendMissingElements", "values")).distinct())) }) }
                }
                result = set(result, names, value)
            }
            // Wie in firebase/firestore.rules
            if (path.startsWith("scores/")) {
                val allowed = setOf("name", "week", "weekKey", "month", "monthKey", "total", "at")
                if (result.keys != allowed || (allowed - "name").any { result.at(it, "integerValue") == null }) return error(403, "Regeln")
            }
            next[path] = result
            writes++
        }
        next.forEach { (path, fields) -> if (fields == null) docs.remove(path) else docs[path] = fields }
        return answer("{}")
    }

    private fun names(path: String) = Regex("`((?:[^`\\\\]|\\\\.)*)`|([^.]+)").findAll(path).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()

    private fun find(fields: JsonObject, names: List<String>): JsonElement? =
        names.drop(1).fold(fields[names[0]] as JsonElement?) { v, n -> v.at("mapValue", "fields", n) }

    private fun set(fields: JsonObject, names: List<String>, value: JsonElement?): JsonObject {
        val name = names[0]
        val new = if (names.size == 1) value else {
            val inner = fields.at(name, "mapValue", "fields") as? JsonObject ?: JsonObject(emptyMap())
            buildJsonObject { put("mapValue", buildJsonObject { put("fields", set(inner, names.drop(1), value)) }) }
        }
        return JsonObject(if (new == null || new is JsonNull) fields - name else fields + (name to new))
    }
}

internal fun text(value: String) = JsonPrimitive(value)
