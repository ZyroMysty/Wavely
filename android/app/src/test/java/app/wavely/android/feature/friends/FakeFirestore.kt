package app.wavely.android.feature.friends

import app.wavely.android.account.FirestoreValue
import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.util.Base64
import java.util.TreeMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

/**
 * Nachgestelltes Firestore im Speicher: lesen, auflisten, abfragen (Gleich und „enthält“), schreiben.
 * Prüft keine Regeln – dafür laufen dieselben Tests gegen den Firebase-Emulator (siehe [firestoreUrl]).
 */
class FakeFirestore : Dispatcher() {
    private val server = MockWebServer().also { it.dispatcher = this }
    val docs = TreeMap<String, JsonObject>()

    fun start(): String {
        server.start()
        return server.url("/v1").toString()
    }

    fun stop() = server.close()

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.substringAfter("/databases/(default)/")
        val body = request.body?.utf8()?.ifEmpty { null }?.let(AppJson::parseToJsonElement)
        return when {
            path == "documents:commit" -> commit(body.list("writes"))
            path == "documents:batchGet" -> ok(JsonArray(body.list("documents").map { n ->
                val p = n.str()!!.substringAfter("/documents/")
                buildJsonObject { docs[p]?.let { put("found", doc(p, it)) } ?: put("missing", n) }
            }))
            path.endsWith(":runQuery") -> query(body.at("structuredQuery"))
            path.removePrefix("documents/").count { it == '/' } % 2 == 1 ->
                docs[path.removePrefix("documents/")]?.let { ok(doc(path.removePrefix("documents/"), it)) } ?: MockResponse(404, body = "{}")
            else -> {
                val prefix = path.removePrefix("documents/") + "/"
                ok(buildJsonObject { put("documents", JsonArray(docs.filter { (p, _) -> p.startsWith(prefix) && '/' !in p.removePrefix(prefix) }.map { (p, d) -> doc(p, d) })) })
            }
        }
    }

    private fun commit(writes: List<JsonElement>): MockResponse {
        val target = { w: JsonElement -> (w.str("delete") ?: w.str("update", "name"))!!.substringAfter("/documents/") }
        if (writes.any { w -> w.str("currentDocument", "exists")?.let { (target(w) in docs).toString() != it } == true }) {
            return MockResponse(409, body = """{"error":{"message":"already exists"}}""")
        }
        for (w in writes) {
            val path = target(w)
            if (w.str("delete") != null) docs.remove(path)
            else {
                val fields = FirestoreValue.fromFields(w.at("update", "fields"))
                docs[path] = if (w.at("updateMask") == null) fields else JsonObject(docs[path].orEmpty() + fields)
            }
        }
        return ok(JsonObject(emptyMap()))
    }

    private fun query(q: JsonElement?): MockResponse {
        val collection = q.str("from", 0, "collectionId") + "/"
        val filters = q.list("where", "compositeFilter", "filters").ifEmpty { listOfNotNull(q.at("where")) }.map { it.at("fieldFilter") }
        val hits = docs.filter { (path, d) ->
            path.startsWith(collection) && filters.all { f ->
                val want = FirestoreValue.decode(f.at("value"))
                val have = d[f.str("field", "fieldPath")!!]
                if (f.str("op") == "ARRAY_CONTAINS") want in have.list() else want == have
            }
        }
        return ok(JsonArray(hits.map { (p, d) -> buildJsonObject { put("document", doc(p, d)) } }))
    }

    private fun doc(path: String, data: JsonObject) = buildJsonObject {
        put("name", "projects/wavely-cf217/databases/(default)/documents/$path")
        put("fields", FirestoreValue.toFields(data))
    }

    private fun ok(body: JsonElement) = MockResponse(200, body = body.toString())
}

/**
 * Adresse des Firestore-Emulators mit den echten Regeln aus `firebase/firestore.rules`, z. B.
 * `http://127.0.0.1:8189/v1`; ohne die Variable wird Firestore nachgestellt.
 */
val firestoreUrl: String? = System.getenv("WAVELY_TEST_FIRESTORE")

/** Unterschriftsloses Token, wie es nur die Emulatoren annehmen */
fun testToken(uid: String): String {
    val seconds = System.currentTimeMillis() / 1000
    val encode = { v: JsonObject -> Base64.getUrlEncoder().withoutPadding().encodeToString(v.toString().toByteArray()) }
    val head = buildJsonObject {
        put("alg", "none")
        put("typ", "JWT")
    }
    val claims = buildJsonObject {
        put("sub", uid)
        put("user_id", uid)
        put("aud", "wavely-cf217")
        put("iss", "https://securetoken.google.com/wavely-cf217")
        put("iat", seconds)
        put("auth_time", seconds)
        put("exp", seconds + 3600)
        putJsonObject("firebase") { put("sign_in_provider", "password") }
    }
    return "${encode(head)}.${encode(claims)}."
}
