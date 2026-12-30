package app.wavely.android.account

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import java.nio.file.Files
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Gegen einen nachgestellten Server, nie gegen das echte Firebase */
class AccountTest {
    private val server = MockWebServer()
    private val files = JsonFiles(Files.createTempDirectory("wavely").toFile())

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun account() = server.url("").toString().trimEnd('/').let { Account(files, OkHttpClient(), "$it/id", "$it/token", "$it/fs") }
    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse(code, body = body))
    private fun sent() = server.takeRequest().let { it.target to AppJson.parseToJsonElement(it.body!!.utf8()) }
    private val signedIn = """{"localId":"u1","email":"a@b.de","displayName":"Test","idToken":"id1","refreshToken":"r1"}"""

    private fun loggedIn() = account().also { a ->
        answer(signedIn)
        runBlocking { a.login(" a@b.de ", "geheim") }
        server.takeRequest()
    }

    @Test
    fun loginIsRememberedAndRenewed() = runBlocking {
        val first = account()
        answer(signedIn)
        first.login(" a@b.de ", "geheim")
        val (path, body) = sent()
        assertEquals("/id/accounts:signInWithPassword", path.substringBefore('?'))
        assertEquals("a@b.de", body.str("email"))
        assertEquals("id1", first.idToken())

        // Neu gestartet: Das Token fehlt und wird geholt, das erneuerte Geheimnis gespeichert
        val second = account()
        assertEquals("Test", second.session.value?.name)
        answer("""{"id_token":"id2","refresh_token":"r2"}""")
        assertEquals("id2", second.idToken())
        assertEquals("id2", second.idToken())
        assertEquals("grant_type=refresh_token&refresh_token=r1", server.takeRequest().body!!.utf8())
        assertEquals("r2", account().session.value?.refreshToken)
        assertEquals(first.session.value?.device, second.session.value?.device)

        second.logout()
        assertNull(account().session.value)
        assertEquals(Cause.LOGIN_EXPIRED, (runCatching { second.idToken() }.exceptionOrNull() as WavelyException).reason)
    }

    @Test
    fun registerSetsTheName() = runBlocking {
        val a = account()
        answer("""{"localId":"u1","email":"a@b.de","idToken":"id1","refreshToken":"r1"}""")
        answer("{}")
        a.register(" Mia ", "a@b.de", "geheim")
        assertEquals("/id/accounts:signUp", sent().first.substringBefore('?'))
        assertEquals("Mia", sent().second.str("displayName"))
        assertEquals("Mia", a.session.value?.name)
    }

    @Test
    fun errorsAreGerman() {
        fun message(code: String): String? {
            answer("""{"error":{"message":"$code"}}""", 400)
            return runCatching { runBlocking { account().login("a", "b") } }.exceptionOrNull()?.message
        }
        assertEquals("E-Mail oder Passwort stimmt nicht.", message("INVALID_LOGIN_CREDENTIALS"))
        assertEquals("Das Passwort muss mindestens 6 Zeichen haben.", message("WEAK_PASSWORD : Password should be at least 6 characters"))
        assertNull(account().session.value)
        server.close()
        assertEquals("Keine Verbindung – bist du online?", runCatching { runBlocking { account().login("a", "b") } }.exceptionOrNull()?.message)
    }

    @Test
    fun commitWithMaskAndTransforms() = runBlocking {
        val a = loggedIn()
        answer("{}")
        a.firestore.commit(
            Write.merge(
                "users/u1/state/settings",
                buildJsonObject { put("values", buildJsonObject { put("theme", "light") }) },
                listOf(Write.field("values", "theme"), Write.field("values", "youtube:PL-1")),
            ).serverTime("updatedAt").increment("n", 2).appendMissing("tags", listOf(JsonPrimitive("x"))),
            Write.delete("users/u1/friends/u2").onlyIfExists(true),
        )
        val request = server.takeRequest()
        assertEquals("Bearer id1", request.headers["Authorization"])
        assertEquals("/fs/projects/wavely-cf217/databases/(default)/documents:commit", request.target)
        val writes = AppJson.parseToJsonElement(request.body!!.utf8())
        val w = writes.at("writes", 0)
        assertEquals("projects/wavely-cf217/databases/(default)/documents/users/u1/state/settings", w.str("update", "name"))
        assertEquals("light", w.str("update", "fields", "values", "mapValue", "fields", "theme", "stringValue"))
        assertEquals(listOf("values.theme", "values.`youtube:PL-1`"), w.list("updateMask", "fieldPaths").map { it.str() })
        assertEquals("REQUEST_TIME", w.str("updateTransforms", 0, "setToServerValue"))
        assertEquals("2", w.str("updateTransforms", 1, "increment", "integerValue"))
        assertEquals("x", w.str("updateTransforms", 2, "appendMissingElements", "values", 0, "stringValue"))
        assertEquals("true", writes.str("writes", 1, "currentDocument", "exists"))
    }

    @Test
    fun developmentVersionsNeverWriteToTheRealDatabase() = runBlocking {
        val real = Firestore(OkHttpClient(), { error("keine Anfrage") })
        val refused = runCatching { real.commit(Write.delete("users/u1")) }.exceptionOrNull()
        assertEquals("In der Entwicklungsversion ist das ausgeschaltet.", refused?.message)
    }

    @Test
    fun readAndQuery() = runBlocking {
        val fs = loggedIn().firestore
        answer("""{"error":{"code":404}}""", 404)
        assertNull(fs.get("users/x"))
        server.takeRequest()

        answer("""[{"readTime":"x"},{"document":{"name":"projects/p/databases/(default)/documents/users/u1/plays/p7","fields":{"at":{"timestampValue":"2026-12-30T01:02:03.004Z"},"n":{"integerValue":"5"},"l":{"arrayValue":{}},"m":{"mapValue":{"fields":{"x":{"nullValue":null}}}}}}}]""")
        val docs = fs.query("plays", listOf(Filter.after("at", 0)), "users/u1", orderBy = "at")
        assertEquals("p7", docs.single().id)
        assertEquals("5", docs[0].data.str("n"))
        assertEquals(JsonNull, docs[0].data.at("m", "x"))
        assertEquals(1798592523004, FirestoreValue.millis(docs[0].data.str("at")))
        val (path, body) = sent()
        assertEquals(true, path.endsWith("documents/users/u1:runQuery"))
        assertEquals("1970-01-01T00:00:00Z", body.str("structuredQuery", "where", "fieldFilter", "value", "timestampValue"))

        answer("""{"documents":[{"name":"a/b/1"}],"nextPageToken":"w"}""")
        answer("""{"documents":[{"name":"a/b/2"}]}""")
        assertEquals(listOf("1", "2"), fs.list("a/b").map { it.id })

        answer("""[{"error":{"message":"kaputt"}}]""", 403)
        assertEquals("Firebase verweigert den Zugriff", runCatching { fs.query("x", emptyList()) }.exceptionOrNull()?.message)
    }

    @Test
    fun renameChangesAccountAndProfile() = runBlocking {
        val a = loggedIn()
        answer("{}")
        answer("""{"name":"x/u1","fields":{"createdAt":{"stringValue":"2026-01-01T00:00:00Z"}}}""")
        answer("{}")
        a.rename(" Mia ")
        assertEquals("Mia", sent().second.str("displayName"))
        assertEquals("Mia", account().session.value?.name)
        server.takeRequest()
        val w = sent().second.at("writes", 0)
        assertEquals("Mia", w.str("update", "fields", "name", "stringValue"))
        // Das Registrierungsdatum bleibt, wie es ist
        assertEquals(listOf("name", "lastActive"), w.list("updateMask", "fieldPaths").map { it.str() })
        assertEquals("Bitte einen Namen eingeben.", runCatching { a.rename("  ") }.exceptionOrNull()?.message)
    }

    @Test
    fun newProfileGetsTheRegistrationDate() = runBlocking {
        val a = loggedIn()
        answer("{}", 404)
        answer("""{"users":[{"createdAt":"1767225600000"}]}""")
        answer("{}")
        a.touchProfile(1798592523004)
        server.takeRequest()
        assertEquals("/id/accounts:lookup", sent().first.substringBefore('?'))
        val body = sent().second
        val fields = body.at("writes", 0, "update", "fields") as JsonObject
        assertEquals("2026-01-01T00:00:00Z", fields.str("createdAt", "stringValue"))
        assertEquals("2026-12-30T01:02:03Z", fields.str("lastActive", "stringValue"))
        assertEquals(setOf("name", "lastActive", "createdAt"), fields.keys)
    }

    /** Beantwortet jede Anfrage passend zum Pfad und merkt sich, was geändert wurde */
    private fun cloud(refuse: (String) -> Int?): Pair<MutableList<String>, MutableList<String>> {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val writes = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val path = request.target.substringBefore('?').substringAfter("documents")
                val body = request.body?.utf8().orEmpty()
                calls += path
                refuse(path)?.let { return MockResponse(it, body = "{}") }
                fun docs(vararg d: String) = d.joinToString(",", "[", "]") { """{"document":$it}""" }
                return MockResponse(body = when {
                    path.endsWith(":signInWithPassword") -> signedIn
                    path == ":commit" -> {
                        AppJson.parseToJsonElement(body).list("writes").forEach { w ->
                            writes += (w.str("delete")?.let { "- $it" } ?: "leave ${w.str("update", "name")}").replace("projects/wavely-cf217/databases/(default)/documents/", "")
                        }
                        "{}"
                    }
                    path == ":runQuery" -> when {
                        "sharedPlaylists" in body -> docs("""{"name":"d/own","fields":{"owner":{"stringValue":"u1"}}}""", """{"name":"d/other","fields":{"owner":{"stringValue":"u2"}}}""")
                        "friendships" in body -> docs("""{"name":"d/u1_u2"}""")
                        "\"to\"" in body -> docs("""{"name":"d/m1"}""")
                        else -> "[]"
                    }
                    path == "/users/u1" -> """{"name":"d/u1","fields":{"friendCode":{"stringValue":"ABC"}}}"""
                    path == "/sharedPlaylists/own/items" -> """{"documents":[{"name":"d/i1"}]}"""
                    path.startsWith("/users/u1/") -> """{"documents":[{"name":"d/x"}]}"""
                    else -> "{}"
                })
            }
        }
        return calls to writes
    }

    @Test
    fun deletingRemovesEverything() = runBlocking {
        val a = loggedIn()
        val others = Collections.synchronizedList(mutableListOf<String?>())
        val (calls, writes) = cloud { path ->
            // Andere Funktionen dürfen währenddessen nichts neu anlegen
            if (path.startsWith("/users/u1/")) others += runBlocking { runCatching { a.idToken() }.exceptionOrNull()?.message }
            null
        }
        a.delete("geheim")
        assertEquals(setOf<String?>("Dein Konto wird gerade gelöscht."), others.toSet())
        assertEquals(
            listOf(
                "- sharedPlaylists/own/items/i1", "- sharedPlaylists/own", "leave sharedPlaylists/other", "- friendcodes/ABC", "- activity/u1",
                "- friendships/u1_u2", "- inbox/m1", "- scores/u1", "- users/u1/plays/x", "- users/u1/playlists/x", "- users/u1/blocks/x",
                "- users/u1/points/x", "- users/u1/state/x", "- users/u1",
            ),
            writes.toList(),
        )
        assertEquals("/id/accounts:delete", calls.last())
        assertNull(account().session.value)
    }

    @Test
    fun brokenDeletionKeepsTheAccount() = runBlocking {
        val a = loggedIn()
        // Falsches Passwort: nichts wird angefasst
        val (first, _) = cloud { if (it.endsWith("signInWithPassword")) 400 else null }
        assertEquals(true, runCatching { a.delete("falsch") }.isFailure)
        assertEquals(1, first.size)
        // Eigene Daten lassen sich nicht löschen: Das Konto bleibt für einen zweiten Versuch
        val (calls, _) = cloud { if (it == "/users/u1/state") 503 else null }
        assertEquals(true, runCatching { a.delete("geheim") }.exceptionOrNull()?.message?.startsWith("Das Löschen hat nicht ganz geklappt"))
        assertFalse(calls.any { it.endsWith("accounts:delete") })
        assertEquals("u1", account().session.value?.uid)
        // Fremde Bereiche, die die Regeln sperren, halten das Löschen nicht auf
        cloud { if (it == ":runQuery") 403 else null }
        a.delete("geheim")
        assertNull(a.session.value)
    }

    private fun reports(a: Account) = Reports(OkHttpClient(), a, "1.2", "Android 16 (Test)", server.url("fs").toString())

    @Test
    fun feedbackFitsTheRules() = runBlocking {
        val a = account()
        answer("{}")
        reports(a).feedback(FeedbackKind.IDEA, "  Mehr Farben ", " ", withInfo = false)
        val request = server.takeRequest()
        assertNull(request.headers["Authorization"])
        assertEquals("/fs/projects/wavely-cf217/databases/(default)/documents/feedback", request.target.substringBefore('?'))
        val fields = AppJson.parseToJsonElement(request.body!!.utf8()).at("fields") as JsonObject
        assertEquals(setOf("kind", "text", "contact", "createdAt", "uid", "version", "system"), fields.keys)
        assertEquals("idea", fields.str("kind", "stringValue"))
        assertEquals("Mehr Farben", fields.str("text", "stringValue"))
        for (k in listOf("contact", "uid", "version", "system")) assertEquals(setOf("nullValue"), (fields[k] as JsonObject).keys)

        val b = loggedIn()
        answer("{}")
        reports(b).feedback(FeedbackKind.BUG, "x".repeat(6000), "y".repeat(300), withInfo = true)
        val second = server.takeRequest()
        assertEquals("Bearer id1", second.headers["Authorization"])
        val f = AppJson.parseToJsonElement(second.body!!.utf8()).at("fields")
        assertEquals(5000, f.str("text", "stringValue")?.length)
        assertEquals(200, f.str("contact", "stringValue")?.length)
        assertEquals("u1", f.str("uid", "stringValue"))
        assertEquals("Android 16 (Test)", f.str("system", "stringValue"))
        answer("{}", 403)
        assertEquals(true, runCatching { reports(b).feedback(FeedbackKind.BUG, "x", "", true) }.isFailure)
    }

    @Test
    fun errorReportsNameNobody() = runBlocking {
        val a = loggedIn()
        answer("{}")
        reports(a).error(app.wavely.android.core.ErrorReport("wiedergabe", "z".repeat(3000), null))
        val request = server.takeRequest()
        assertNull(request.headers["Authorization"])
        assertEquals("errors", request.target.substringBefore('?').substringAfterLast('/'))
        val f = AppJson.parseToJsonElement(request.body!!.utf8()).at("fields") as JsonObject
        assertEquals(setOf("area", "message", "context", "version", "system", "uid", "createdAt"), f.keys)
        assertEquals(setOf("nullValue"), (f["uid"] as JsonObject).keys)
        assertEquals(2000, f.str("message", "stringValue")?.length)
        assertEquals("", f.str("context", "stringValue"))
    }

    @Test
    fun valuesSurviveTheRoundTrip() {
        val v = AppJson.parseToJsonElement("""{"s":"1","i":12,"d":1.5,"b":true,"n":null,"l":[1,"a",{"x":[]}],"o":{"k":{}}}""") as JsonObject
        assertEquals(v, FirestoreValue.fromFields(FirestoreValue.toFields(v)))
        // Geheimnisse gehören nicht ins Protokoll
        assertFalse(Session("u", "mail", "n", "geheim", "d").toString().contains("geheim"))
    }
}
