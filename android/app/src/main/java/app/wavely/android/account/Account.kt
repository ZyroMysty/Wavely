package app.wavely.android.account

import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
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
    firestoreBase: String = "https://firestore.googleapis.com/v1",
) {
    private val _session = MutableStateFlow(files.read<Session>(FILE)?.takeIf { it.uid.isNotEmpty() && it.refreshToken.isNotEmpty() })
    val session: StateFlow<Session?> = _session.asStateFlow()

    val firestore = Firestore(http, ::idToken, firestoreBase)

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
    suspend fun idToken(): String = tokenLock.withLock {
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
        private const val API_KEY = "AIzaSyD1Tu2lqe2vUPmUtWIUttDUfmXwwtlACEg"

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
