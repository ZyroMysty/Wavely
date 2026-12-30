package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WEB_USER_AGENT
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.store.JsonFiles
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request

/** YouTube hat die Anfrage als „nicht angemeldet“ beantwortet */
class LoginExpiredException : WavelyException(Cause.LOGIN_EXPIRED, "Anmeldung abgelaufen")

@Serializable
data class YtCookies(
    val cookie: String,
    /** X-Goog-AuthUser: welches der angemeldeten Konten */
    val sessionIndex: String = "0",
    /** X-Goog-PageId: Zweitkanal (Markenkonto) */
    val pageId: String? = null,
) {
    /** Anmelde-Header wie im Browser: SAPISIDHASH <Zeit>_<SHA1(Zeit SAPISID Origin)> */
    fun authorization(origin: String, seconds: Long = System.currentTimeMillis() / 1000): String? {
        val sapisid = cookie.split(";").map { it.trim() }
            .firstNotNullOfOrNull { c -> listOf("SAPISID=", "__Secure-3PAPISID=").firstOrNull(c::startsWith)?.let(c::removePrefix) } ?: return null
        val hash = MessageDigest.getInstance("SHA-1").digest("$seconds $sapisid $origin".toByteArray())
        return "SAPISIDHASH ${seconds}_" + hash.joinToString("") { "%02x".format(it) }
    }
}

enum class YtLoginState { LOGGED_OUT, LOGGED_IN, EXPIRED }

/**
 * Anmeldung bei YouTube Music über Browser-Cookies (wie `native/src/logins.rs`). Die Cookies liegen
 * nur im privaten App-Ordner; nie in Protokoll oder Berichte aufnehmen.
 *
 * [renew] holt frische Cookies aus dem gespeicherten Browserprofil (siehe [WebLogin.refresh]).
 */
class YtLogin(private val files: JsonFiles, private val http: OkHttpClient, private val renew: suspend () -> String?) {
    @Volatile
    var cookies: YtCookies? = files.read<YtCookies>(FILE)
        private set

    private val _state = MutableStateFlow(if (cookies == null) YtLoginState.LOGGED_OUT else YtLoginState.LOGGED_IN)
    val state: StateFlow<YtLoginState> = _state.asStateFlow()

    private val renewLock = Mutex()
    private var renewedAt = 0L

    /** Cookies prüfen und übernehmen. Wirft, wenn damit niemand angemeldet ist. */
    suspend fun accept(cookie: String) {
        val session = withContext(Dispatchers.IO) { readSession(cookie) }
        withContext(Dispatchers.IO) { files.write(FILE, session) }
        cookies = session
        _state.value = YtLoginState.LOGGED_IN
    }

    fun logout() {
        cookies = null
        files.delete(FILE)
        _state.value = YtLoginState.LOGGED_OUT
    }

    /**
     * Anfrage mit Anmeldung: Ist sie abgelaufen, einmal erneuern und die Anfrage wiederholen
     * (wie `with_yt_login` in `native/src/menu.rs`).
     */
    suspend fun <T> withLogin(request: suspend () -> T): T {
        val started = System.nanoTime()
        try {
            return request()
        } catch (e: LoginExpiredException) {
            if (!renewLogin(started)) throw e
        }
        return request()
    }

    /** [since]: Beginn der gescheiterten Anfrage – wurde seitdem schon erneuert, reicht das */
    private suspend fun renewLogin(since: Long): Boolean = renewLock.withLock {
        if (renewedAt != 0L && renewedAt - since > 0) return true
        if (_state.value != YtLoginState.LOGGED_IN) return false
        val ok = try {
            renew()?.let { accept(it) } != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginExpiredException) {
            false
        }
        if (ok) renewedAt = System.nanoTime() else _state.value = YtLoginState.EXPIRED
        ok
    }

    /** Konto-Index und Kanal stehen im HTML der YouTube-Seite */
    private suspend fun readSession(cookie: String): YtCookies {
        val request = Request.Builder().url("https://www.youtube.com/results?search_query=")
            .header("Cookie", cookie).header("User-Agent", WEB_USER_AGENT).build()
        return parseSession(cookie, http.fetch(request).body)
    }

    companion object {
        private const val FILE = "ytm/login.json"
        private val SESSION_ID = Regex("\"USER_SESSION_ID\":\"\\d+?\"")
        private val SYNC_ID = Regex("\"datasyncId\":\"([\\w|]+?)\"")
        private val SESSION_INDEX = Regex("\"SESSION_INDEX\":\"(\\d+?)\"")

        fun parseSession(cookie: String, html: String): YtCookies {
            if (!SESSION_ID.containsMatchIn(html)) throw LoginExpiredException()
            // „Kanal||Nutzer“ bei einem Zweitkanal, sonst „Nutzer||“
            val ids = SYNC_ID.find(html)?.groupValues?.get(1).orEmpty().split("||")
            return YtCookies(
                cookie = cookie,
                sessionIndex = SESSION_INDEX.find(html)?.groupValues?.get(1) ?: "0",
                pageId = ids[0].takeIf { ids.size > 1 && ids[1].isNotEmpty() },
            )
        }

        fun hasLogin(cookie: String?) = cookie.orEmpty().split(";").any { it.trim().startsWith("SAPISID=") }
    }
}
