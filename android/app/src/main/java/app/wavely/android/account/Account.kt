package app.wavely.android.account

import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Angemeldetes Wavely-Konto (`account.json`, Felder wie am PC). Enthält ein Geheimnis: nie protokollieren. */
@Serializable
data class Session(
    val uid: String = "",
    val email: String = "",
    val name: String = "",
    val refreshToken: String = "",
    /** Kennung dieses Geräts (eigene Einträge nicht doppelt herunterladen) */
    val device: String = "",
) {
    override fun toString() = "Session($uid)"
}

/** Fehler mit fertigem deutschen Satz für die Oberfläche */
class AccountException(message: String, cause: Cause = Cause.OTHER) : WavelyException(cause, message)

/**
 * Wavely-Konto über die REST-Schnittstellen von Firebase (wie `native/src/account.rs`): Anmeldung mit
 * E-Mail und Passwort, Daten in [firestore].
 */
class Account(
    private val files: JsonFiles,
    private val http: OkHttpClient,
    private val identity: String = "https://identitytoolkit.googleapis.com/v1",
    private val secureToken: String = "https://securetoken.googleapis.com/v1",
    firestoreBase: String = Firestore.LIVE,
) {
    private val _session = MutableStateFlow(files.read<Session>(FILE)?.takeIf { it.uid.isNotEmpty() && it.refreshToken.isNotEmpty() })
    val session: StateFlow<Session?> = _session.asStateFlow()

    val firestore = Firestore(http, ::idToken, firestoreBase)

    /** Nur zum Löschen des Kontos: Solange das läuft, bekommt niemand sonst Zugriff und legt etwas neu an */
    private val cleanup = Firestore(http, ::freshToken, firestoreBase)

    @Volatile
    private var deleting = false

    private class Token(val uid: String, val value: String, val at: Long)

    private val tokenLock = Mutex()
    private var token: Token? = null

    suspend fun login(email: String, password: String) {
        start(auth("signInWithPassword") {
            put("email", email.trim())
            put("password", password)
            put("returnSecureToken", true)
        })
    }

    suspend fun register(name: String, email: String, password: String) {
        val value = auth("signUp") {
            put("email", email.trim())
            put("password", password)
            put("returnSecureToken", true)
        }
        val wanted = name.trim()
        if (wanted.isNotEmpty()) {
            try {
                auth("update") {
                    put("idToken", value.str("idToken"))
                    put("displayName", wanted)
                    put("returnSecureToken", false)
                }
            } catch (_: AccountException) {
                // Das Konto steht schon; der Name lässt sich später ändern
            }
        }
        start(value, wanted)
    }

    /** Schickt eine E-Mail zum Zurücksetzen */
    suspend fun resetPassword(email: String) {
        auth("sendOobCode") {
            put("requestType", "PASSWORD_RESET")
            put("email", email.trim())
        }
    }

    /** Anzeigenamen ändern */
    suspend fun rename(name: String) {
        val wanted = name.trim().ifEmpty { throw AccountException("Bitte einen Namen eingeben.") }
        val token = idToken()
        auth("update") {
            put("idToken", token)
            put("displayName", wanted)
            put("returnSecureToken", false)
        }
        val renamed = _session.updateAndGet { it?.copy(name = wanted) } ?: return
        files.write(FILE, renamed)
        touchProfile()
    }

    /**
     * Profil-Dokument `users/{uid}` mit Name, Registrierung und „zuletzt aktiv“ anlegen bzw. auffrischen.
     * Keine E-Mail-Adresse im Dokument.
     */
    suspend fun touchProfile(now: Long = System.currentTimeMillis()) {
        val session = _session.value ?: return
        val path = "users/${session.uid}"
        fun time(millis: Long) = Instant.ofEpochSecond(millis / 1000).toString()
        val known = firestore.get(path)?.containsKey("createdAt") == true
        // Registrierungsdatum aus dem Konto (für Konten von vor diesem Dokument)
        val created = if (known) null else {
            val token = idToken()
            try {
                auth("lookup") { put("idToken", token) }.str("users", 0, "createdAt")?.toLongOrNull()
            } catch (_: AccountException) {
                null
            } ?: now
        }
        firestore.commit(Write.merge(path, buildJsonObject {
            put("name", session.name)
            put("lastActive", time(now))
            created?.let { put("createdAt", time(it)) }
        }))
    }

    /**
     * Konto und alle Daten in der Cloud löschen (wie `delete_account` in `native/src/account.rs`). Bricht
     * die Verbindung mittendrin ab, bleibt das Konto bestehen und man kann es noch einmal versuchen.
     */
    suspend fun delete(password: String) {
        deleting = true
        try {
            deleteAll(password)
        } finally {
            deleting = false
        }
    }

    private suspend fun deleteAll(password: String) {
        val session = _session.value ?: throw AccountException("Nicht angemeldet", Cause.LOGIN_EXPIRED)
        val value = auth("signInWithPassword") {
            put("email", session.email)
            put("password", password)
            put("returnSecureToken", true)
        }
        val uid = session.uid
        val id = value.str("idToken").orEmpty()
        tokenLock.withLock { token = Token(uid, id, System.nanoTime()) }
        try {
            // Gemeinsame Playlists: eigene löschen, aus fremden austreten
            attempt {
                for (list in cleanup.query("sharedPlaylists", listOf(Filter("members", "ARRAY_CONTAINS", JsonPrimitive(uid))))) attempt {
                    val path = "sharedPlaylists/${list.id}"
                    if (list.data.str("owner") == uid) {
                        cleanup.commit(cleanup.list("$path/items").map { Write.delete("$path/items/${it.id}") } + Write.delete(path))
                    } else {
                        cleanup.commit(Write.merge(path, JsonObject(emptyMap()), emptyList()).removeFromArray("members", listOf(JsonPrimitive(uid))).onlyIfExists(true))
                    }
                }
            }
            // Freunde: Code, Aktivität, Freundschaften und Nachrichten; dazu der Punktestand
            attempt { cleanup.get("users/$uid").str("friendCode")?.let { cleanup.commit(Write.delete("friendcodes/$it")) } }
            attempt { cleanup.commit(Write.delete("activity/$uid")) }
            deleteFound("friendships", Filter("members", "ARRAY_CONTAINS", JsonPrimitive(uid)))
            deleteFound("inbox", Filter("to", "EQUAL", JsonPrimitive(uid)))
            deleteFound("inbox", Filter("from", "EQUAL", JsonPrimitive(uid)))
            attempt { cleanup.commit(Write.delete("scores/$uid")) }
            for (name in listOf("plays", "playlists", "blocks", "points", "state")) {
                cleanup.commit(cleanup.list("users/$uid/$name").map { Write.delete("users/$uid/$name/${it.id}") })
            }
            cleanup.commit(Write.delete("users/$uid"))
        } catch (e: IOException) {
            val cause = Problem.classify(e)
            throw AccountException("Das Löschen hat nicht ganz geklappt, dein Konto gibt es noch. ${cause.hint("Der Wavely-Server")}", cause)
        }
        auth("delete") { put("idToken", id) }
        logout()
    }

    private suspend fun deleteFound(collection: String, filter: Filter) = attempt {
        while (true) {
            val found = cleanup.query(collection, listOf(filter))
            cleanup.commit(found.map { Write.delete("$collection/${it.id}") })
            if (found.size < 300) break
        }
    }

    /** Was die Regeln verbieten, darf das Löschen nicht aufhalten; fehlt nur die Verbindung, später nochmal */
    private suspend fun attempt(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            if (Problem.classify(e).temporary) throw e
        }
    }

    fun logout() {
        _session.value = null
        token = null
        files.delete(FILE)
    }

    private suspend fun start(value: JsonElement, name: String = "") {
        val email = value.str("email").orEmpty()
        val session = Session(
            uid = value.str("localId").orEmpty(),
            email = email,
            name = name.ifEmpty { value.str("displayName").orEmpty() }.ifEmpty { email.substringBefore('@') },
            refreshToken = value.str("refreshToken").orEmpty(),
            device = deviceId(),
        )
        tokenLock.withLock { token = Token(session.uid, value.str("idToken").orEmpty(), System.nanoTime()) }
        files.write(FILE, session)
        _session.value = session
    }

    /** Bleibt auch nach dem Abmelden gleich, damit das Gerät nicht als neues zählt */
    private fun deviceId(): String = files.read<String>(DEVICE) ?: UUID.randomUUID().toString().also { files.write(DEVICE, it) }

    /** Gültiges ID-Token (wird nach etwa 50 Minuten erneuert) */
    suspend fun idToken(): String {
        if (deleting) throw AccountException("Dein Konto wird gerade gelöscht.", Cause.SERVICE_DOWN)
        return freshToken()
    }

    private suspend fun freshToken(): String = tokenLock.withLock {
        val session = _session.value ?: throw AccountException("Nicht angemeldet", Cause.LOGIN_EXPIRED)
        token?.takeIf { it.uid == session.uid && System.nanoTime() - it.at < MAX_AGE }?.let { return it.value }
        val body = FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", session.refreshToken).build()
        val value = send(Request.Builder().url("$secureToken/token?key=$API_KEY").post(body).build())
        val refreshed = session.copy(refreshToken = value.str("refresh_token") ?: session.refreshToken)
        // Inzwischen abgemeldet? Dann nichts zurückschreiben
        if (_session.compareAndSet(session, refreshed)) files.write(FILE, refreshed)
        val id = value.str("id_token").orEmpty()
        token = Token(session.uid, id, System.nanoTime())
        id
    }

    private suspend fun auth(endpoint: String, body: JsonObjectBuilder.() -> Unit): JsonElement = send(
        Request.Builder().url("$identity/accounts:$endpoint?key=$API_KEY")
            .post(buildJsonObject(body).toString().toRequestBody("application/json".toMediaType())).build(),
    )

    private suspend fun send(request: Request): JsonElement {
        val response = try {
            http.fetch(request)
        } catch (_: IOException) {
            throw AccountException("Keine Verbindung – bist du online?", Cause.OFFLINE)
        }
        val value = runCatching { AppJson.parseToJsonElement(response.body) }.getOrNull()
        if (response.ok && value != null) return value
        throw error(value.str("error", "message").orEmpty())
    }

    companion object {
        private const val FILE = "account.json"
        private const val DEVICE = "device.json"
        private const val MAX_AGE = 50L * 60 * 1_000_000_000

        /** Öffentlicher Wert des Wavely-Firebase-Projekts (kein Geheimnis; geschützt durch die Firestore-Regeln) */
        internal const val API_KEY = "AIzaSyD1Tu2lqe2vUPmUtWIUttDUfmXwwtlACEg"

        /** Firebase-Fehlercodes in verständliche Sätze */
        fun error(message: String): AccountException = when (message.substringBefore(' ')) {
            "INVALID_EMAIL" -> AccountException("Diese E-Mail-Adresse ist ungültig.")
            "MISSING_EMAIL" -> AccountException("Bitte eine E-Mail-Adresse eingeben.")
            "MISSING_PASSWORD" -> AccountException("Bitte ein Passwort eingeben.")
            "WEAK_PASSWORD" -> AccountException("Das Passwort muss mindestens 6 Zeichen haben.")
            "EMAIL_EXISTS" -> AccountException("Mit dieser E-Mail gibt es schon ein Konto – melde dich an.")
            "INVALID_LOGIN_CREDENTIALS", "INVALID_PASSWORD" -> AccountException("E-Mail oder Passwort stimmt nicht.")
            "EMAIL_NOT_FOUND" -> AccountException("Zu dieser E-Mail gibt es kein Konto.")
            "TOO_MANY_ATTEMPTS_TRY_LATER" -> AccountException("Zu viele Versuche – bitte kurz warten.")
            "USER_DISABLED" -> AccountException("Dieses Konto ist gesperrt.")
            "TOKEN_EXPIRED", "INVALID_REFRESH_TOKEN", "USER_NOT_FOUND" -> AccountException("Bitte melde dich neu an.", Cause.LOGIN_EXPIRED)
            else -> AccountException("Das hat nicht geklappt – bitte später nochmal versuchen.", Cause.SERVICE_DOWN)
        }
    }
}
