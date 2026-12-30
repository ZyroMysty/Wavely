package app.wavely.android.account

import app.wavely.android.BuildConfig
import app.wavely.android.core.Cause
import app.wavely.android.core.HttpResult
import app.wavely.android.core.WavelyException
import app.wavely.android.core.at
import app.wavely.android.core.fetch
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Ein Dokument: ID (letzter Teil des Pfads) und Inhalt als gewöhnliches JSON */
data class Doc(val id: String, val data: JsonObject)

/** Bedingung einer Abfrage. [op]: "EQUAL", "ARRAY_CONTAINS", "GREATER_THAN" … (siehe Firestore-REST) */
data class Filter(val field: String, val op: String, val value: JsonElement) {
    companion object {
        fun after(field: String, millis: Long) = Filter(field, "GREATER_THAN", FirestoreValue.timestamp(millis))
    }
}

/**
 * Firestore über REST (wie in `native/src/account.rs`). Pfade ohne führenden Schrägstrich, z. B.
 * `users/{uid}/state/settings`. Alle Funktionen werfen [WavelyException] mit passender Ursache.
 */
class Firestore(
    private val http: OkHttpClient,
    private val token: suspend () -> String,
    private val base: String = LIVE,
) {
    /** Dokument lesen (`null`, wenn es das nicht gibt) */
    suspend fun get(path: String): JsonObject? {
        val r = send(request("documents/$path"))
        if (r.code == 404) return null
        return FirestoreValue.fromFields(json(r).at("fields"))
    }

    /** Alle Dokumente einer Sammlung, seitenweise */
    suspend fun list(path: String): List<Doc> {
        val out = mutableListOf<Doc>()
        var page: String? = null
        do {
            val value = json(send(request("documents/$path", "pageSize" to "300", "pageToken" to page)))
            out += value.list("documents").map(::doc)
            page = value.str("nextPageToken")
        } while (page != null)
        return out
    }

    /**
     * Abfrage über eine Sammlung. Nur Gleich-Filter oder ein einzelnes Bereichsfeld – dafür braucht
     * Firestore keine eigenen Indizes. [parent]: Dokument, unter dem die Sammlung liegt (leer = oberste Ebene).
     */
    suspend fun query(collection: String, filters: List<Filter>, parent: String = "", orderBy: String? = null, descending: Boolean = false, limit: Int? = 300): List<Doc> {
        val body = buildJsonObject {
            putJsonObject("structuredQuery") {
                putJsonArray("from") { addJsonObject { put("collectionId", collection) } }
                val list = filters.map { f ->
                    buildJsonObject {
                        putJsonObject("fieldFilter") {
                            putJsonObject("field") { put("fieldPath", f.field) }
                            put("op", f.op)
                            put("value", FirestoreValue.encode(f.value))
                        }
                    }
                }
                when (list.size) {
                    0 -> Unit
                    1 -> put("where", list[0])
                    else -> putJsonObject("where") { putJsonObject("compositeFilter") { put("op", "AND"); put("filters", JsonArray(list)) } }
                }
                if (orderBy != null) {
                    putJsonArray("orderBy") {
                        addJsonObject {
                            putJsonObject("field") { put("fieldPath", orderBy) }
                            put("direction", if (descending) "DESCENDING" else "ASCENDING")
                        }
                    }
                }
                limit?.let { put("limit", it) }
            }
        }
        val under = if (parent.isEmpty()) "documents" else "documents/$parent"
        return json(send(request("$under:runQuery").post(body))).list().mapNotNull { it.at("document") }.map(::doc)
    }

    /** Mehrere Dokumente auf einmal (Pfad → Inhalt, `null` = gibt es nicht). Schlägt ganz fehl, wenn eins nicht lesbar ist. */
    suspend fun batchGet(paths: List<String>): Map<String, JsonObject?> {
        if (paths.isEmpty()) return emptyMap()
        val body = buildJsonObject { putJsonArray("documents") { paths.forEach { add(name(it)) } } }
        return json(send(request("documents:batchGet").post(body))).list().mapNotNull { r ->
            r.str("found", "name")?.let { it.removePrefix(name("")) to FirestoreValue.fromFields(r.at("found", "fields")) }
                ?: r.str("missing")?.let { it.removePrefix(name("")) to null }
        }.toMap()
    }

    /** Änderungen schreiben; bis 400 gelten zusammen oder gar nicht, mehr gehen in mehreren Schritten hinaus */
    suspend fun commit(writes: List<Write>) {
        if (writes.isNotEmpty()) noTestWrites(base == LIVE)
        for (chunk in writes.chunked(400)) {
            json(send(request("documents:commit").post(buildJsonObject { put("writes", JsonArray(chunk.map { it.json })) })))
        }
    }

    suspend fun commit(vararg writes: Write) = commit(writes.toList())

    private fun doc(value: JsonElement) = Doc(value.str("name").orEmpty().substringAfterLast('/'), FirestoreValue.fromFields(value.at("fields")))

    private fun request(path: String, vararg query: Pair<String, String?>): Request.Builder {
        val url = "$base/projects/$PROJECT/databases/(default)/$path".toHttpUrl().newBuilder()
        query.forEach { (k, v) -> if (v != null) url.addQueryParameter(k, v) }
        return Request.Builder().url(url.build())
    }

    private fun Request.Builder.post(body: JsonObject) = post(body.toString().toRequestBody("application/json".toMediaType()))

    private suspend fun send(request: Request.Builder): HttpResult = http.fetch(request.header("Authorization", "Bearer ${token()}").build())

    private fun json(r: HttpResult): JsonElement {
        if (r.ok) return AppJson.parseToJsonElement(r.body)
        // Fehler einer Abfrage kommen als Liste
        val value = runCatching { AppJson.parseToJsonElement(r.body) }.getOrNull()
        val detail = value.str("error", "message") ?: value.str(0, "error", "message")
        throw WavelyException(
            when (r.code) {
                401 -> Cause.LOGIN_EXPIRED
                in 500..599, 429 -> Cause.SERVICE_DOWN
                else -> Cause.OTHER
            },
            if (r.code == 403) "Firebase verweigert den Zugriff" else detail ?: "Firebase antwortete mit HTTP ${r.code}",
        )
    }

    companion object {
        const val LIVE = "https://firestore.googleapis.com/v1"
        const val PROJECT = "wavely-cf217"
        fun name(path: String) = "projects/$PROJECT/databases/(default)/documents/$path"
    }
}

/** Entwicklungsversionen und Tests schreiben nie in die echte Datenbank ([live]) */
fun noTestWrites(live: Boolean) {
    if (live && BuildConfig.DEBUG) throw AccountException("In der Entwicklungsversion ist das ausgeschaltet.", Cause.SERVICE_DOWN)
}

/** Eine Änderung für [Firestore.commit] */
class Write private constructor(internal val json: JsonObject) {
    private fun with(key: String, value: JsonElement) = Write(JsonObject(json + (key to value)))

    private fun transform(field: String, key: String, value: JsonElement): Write {
        val step = buildJsonObject {
            put("fieldPath", field)
            put(key, value)
        }
        return with("updateTransforms", JsonArray(json.list("updateTransforms") + step))
    }

    /** Feld auf die Serverzeit setzen (`REQUEST_TIME`) */
    fun serverTime(field: String) = transform(field, "setToServerValue", JsonPrimitive("REQUEST_TIME"))

    fun increment(field: String, by: Long) = transform(field, "increment", FirestoreValue.encode(JsonPrimitive(by)))

    /** Werte an eine Liste anhängen, die noch nicht darin stehen */
    fun appendMissing(field: String, values: List<JsonElement>) = transform(field, "appendMissingElements", array(values))

    fun removeFromArray(field: String, values: List<JsonElement>) = transform(field, "removeAllFromArray", array(values))

    private fun array(values: List<JsonElement>) = buildJsonObject { put("values", JsonArray(values.map(FirestoreValue::encode))) }

    /** Nur schreiben, wenn es das Dokument schon gibt (`true`) bzw. noch nicht gibt (`false`) */
    fun onlyIfExists(exists: Boolean) = with("currentDocument", buildJsonObject { put("exists", exists) })

    companion object {
        /** Ganzes Dokument ersetzen */
        fun set(path: String, data: JsonObject) = Write(
            buildJsonObject {
                putJsonObject("update") {
                    put("name", Firestore.name(path))
                    put("fields", FirestoreValue.toFields(data))
                }
            },
        )

        /**
         * Nur die Felder in [mask] ändern, der Rest bleibt. Tiefer liegende Felder mit [field], z. B.
         * `field("values", "theme")`. Steht ein Feld in [mask], aber nicht in [data], wird es gelöscht.
         */
        fun merge(path: String, data: JsonObject, mask: List<String> = data.keys.map { field(it) }) =
            set(path, data).with("updateMask", buildJsonObject { putJsonArray("fieldPaths") { mask.forEach { add(it) } } })

        fun delete(path: String) = Write(buildJsonObject { put("delete", Firestore.name(path)) })

        private val SIMPLE = Regex("[A-Za-z_][A-Za-z_0-9]*")

        /** Feldpfad; Namen mit Sonderzeichen müssen in Backticks stehen */
        fun field(vararg names: String) = names.joinToString(".") { n ->
            if (SIMPLE.matches(n)) n else "`" + n.replace("\\", "\\\\").replace("`", "\\`") + "`"
        }
    }
}

/** Firestore-Werte ↔ gewöhnliches JSON */
object FirestoreValue {
    private const val TIMESTAMP = "timestampValue"

    /** Zeitpunkt als Firestore-Zeitstempel (nicht als Text), z. B. für [Filter] */
    fun timestamp(millis: Long): JsonObject = buildJsonObject { put(TIMESTAMP, isoTime(millis)) }

    /** RFC 3339 in UTC, auf Millisekunden genau */
    fun isoTime(millis: Long): String = Instant.ofEpochMilli(millis).truncatedTo(ChronoUnit.MILLIS).toString()

    /** Gelesener Zeitstempel in Unix-Millisekunden */
    fun millis(text: String?): Long? = text?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    fun encode(v: JsonElement): JsonObject = when (v) {
        is JsonNull -> buildJsonObject { put("nullValue", JsonNull) }
        is JsonArray -> buildJsonObject { putJsonObject("arrayValue") { put("values", JsonArray(v.map(::encode))) } }
        // Schon fertig umgewandelter Zeitstempel (siehe [timestamp])
        is JsonObject -> if (v.size == 1 && TIMESTAMP in v) v else buildJsonObject { putJsonObject("mapValue") { put("fields", toFields(v)) } }
        is JsonPrimitive -> buildJsonObject {
            when {
                v.isString -> put("stringValue", v.content)
                v.booleanOrNull != null -> put("booleanValue", v)
                v.longOrNull != null -> put("integerValue", v.content)
                else -> put("doubleValue", v.doubleOrNull ?: 0.0)
            }
        }
    }

    fun toFields(v: JsonObject) = JsonObject(v.mapValues { (_, x) -> encode(x) })

    fun decode(v: JsonElement?): JsonElement {
        val (type, value) = (v as? JsonObject)?.entries?.firstOrNull() ?: return JsonNull
        return when (type) {
            "integerValue" -> (value as? JsonPrimitive)?.content?.toLongOrNull()?.let(::JsonPrimitive) ?: JsonNull
            "arrayValue" -> JsonArray(value.list("values").map(::decode))
            "mapValue" -> fromFields(value.at("fields"))
            "stringValue", "doubleValue", "booleanValue", TIMESTAMP -> value
            else -> JsonNull
        }
    }

    fun fromFields(fields: JsonElement?) = JsonObject((fields as? JsonObject).orEmpty().mapValues { (_, v) -> decode(v) })
}
