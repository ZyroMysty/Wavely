package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WEB_USER_AGENT
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.list
import app.wavely.android.core.str
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Tonspuren, die es nur mit Anmeldung gibt */
interface AccountStreams {
    val loggedIn: Boolean

    /** 256 kbit mit YouTube Premium; `null`, wenn es den Song nicht so gibt */
    suspend fun premium(id: String): YtStream?

    /** Song ab 18 */
    suspend fun ageRestricted(id: String, quality: String): YtStream
}

/** Player-Anfragen mit Anmeldung: [AccountStreams] und der YouTube-Verlauf */
class YtPlayer(private val http: OkHttpClient, private val tube: InnerTube, private val login: YtLogin, private val solver: UrlSolver) : AccountStreams {
    override val loggedIn get() = login.state.value == YtLoginState.LOGGED_IN

    override suspend fun premium(id: String): YtStream? {
        val best = streams(id, YtClient.MUSIC).filter { it.bitrate > 200 }.maxByOrNull { it.bitrate } ?: return null
        if (!released(best)) throw WavelyException(Cause.REFUSED, "YouTube gibt die Premium-Datei nicht frei")
        return best.copy(quality = "premium")
    }

    /** Der Fernseher-Zugang braucht am wenigsten Nachweise, die Webseite ist der Ersatz */
    override suspend fun ageRestricted(id: String, quality: String): YtStream {
        var problem: Exception? = null
        for (client in listOf(YtClient.TV, YtClient.MUSIC)) {
            try {
                val stream = YtStreams.choose(streams(id, client), quality)
                if (stream != null && released(stream)) return stream.copy(quality = quality)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Fehlender Altersnachweis ist die hilfreichste Auskunft
                if ((problem as? WavelyException)?.reason != Cause.AGE_UNVERIFIED) problem = e
            }
        }
        throw problem ?: WavelyException(Cause.REFUSED, "YouTube gibt den Song nicht frei")
    }

    /** [auth] = `false` nur zum Testen */
    suspend fun streams(id: String, client: YtClient, auth: Boolean = true): List<YtStream> {
        val response = if (auth) login.withLogin { request(id, client, true) } else request(id, client, false)
        check(response)
        val formats = response.list("streamingData", "adaptiveFormats").filter { it.str("mimeType")?.startsWith("audio/") == true }
        val locked = formats.mapNotNull { f -> locked(f)?.let { f to it } }
        if (locked.isEmpty()) return emptyList()
        return solver.solve(locked.map { it.second }).zip(locked) { url, (format, _) -> url?.let { stream(format, it) } }.filterNotNull()
    }

    private suspend fun request(id: String, client: YtClient, auth: Boolean): JsonObject {
        val timestamp = solver.timestamp()
        return tube.request("player", auth, client) {
            put("videoId", id)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            putJsonObject("playbackContext") { putJsonObject("contentPlaybackContext") { put("signatureTimestamp", timestamp) } }
        }
    }

    /** Lässt sich die Datei bis zum Ende laden? Manche Adressen gelten erst nach ein paar Sekunden, andere nur für den Anfang. */
    suspend fun released(stream: YtStream): Boolean {
        val size = stream.url.toHttpUrl().queryParameter("clen")?.toLongOrNull() ?: return true
        repeat(4) { attempt ->
            if (attempt > 0) delay(2500)
            val request = Request.Builder().url(stream.url).header("User-Agent", stream.userAgent).header("Range", "bytes=${size - 1}-${size - 1}").build()
            if (http.fetch(request).ok) return true
        }
        return false
    }

    /** Song im YouTube-Verlauf eintragen (wie `ytm_report_play` in `native/src/services/ytm.rs`) */
    suspend fun reportPlay(id: String) = login.withLogin {
        val base = request(id, YtClient.MUSIC, true).str("playbackTracking", "videostatsPlaybackUrl", "baseUrl")
            ?: throw WavelyException(Cause.OTHER, "YouTube hat keinen Verlaufs-Link geliefert")
        val cookies = login.cookies ?: throw LoginExpiredException()
        val result = http.fetch(reportRequest(base, cookies, cpn()))
        if (!result.ok) throw InnerTube.httpError(result.code)
    }

    companion object {
        /** Wirft, wenn YouTube den Song auch mit Anmeldung nicht freigibt */
        fun check(response: JsonObject) {
            val status = response.str("playabilityStatus", "status").orEmpty()
            if (status == "OK") return
            val reason = response.str("playabilityStatus", "reason").orEmpty()
            val words = "$status $reason".lowercase().split(Regex("[^\\p{L}]+"))
            val age = response.str("playabilityStatus", "desktopLegacyAgeGateReason") != null || words.any { it == "age" || it == "alter" }
            throw when {
                // Angemeldet und trotzdem gesperrt: Im Google-Konto fehlt der Altersnachweis (in der EU Pflicht)
                age -> WavelyException(Cause.AGE_UNVERIFIED, "Altersnachweis fehlt")
                status == "LOGIN_REQUIRED" -> WavelyException(Cause.REFUSED, "YouTube verlangt eine Bestätigung")
                else -> WavelyException(Cause.UNAVAILABLE, reason.ifEmpty { "Nicht verfügbar" })
            }
        }

        fun locked(format: JsonElement): LockedUrl? {
            format.str("url")?.let { return LockedUrl(it) }
            val q = "https://x/?${format.str("signatureCipher") ?: return null}".toHttpUrl()
            return LockedUrl(q.queryParameter("url") ?: return null, q.queryParameter("s"), q.queryParameter("sp") ?: "signature")
        }

        fun stream(format: JsonElement, url: String): YtStream {
            val bitrate = (format.str("averageBitrate") ?: format.str("bitrate"))?.toIntOrNull() ?: 0
            return YtStream(url, format.str("mimeType")?.substringBefore(';'), bitrate / 1000, System.nanoTime(), signedIn = true)
        }

        fun reportRequest(base: String, login: YtCookies, cpn: String): Request {
            val url = base.toHttpUrl().newBuilder().setQueryParameter("ver", "2").setQueryParameter("c", "WEB_REMIX").setQueryParameter("cpn", cpn).build()
            return Request.Builder().url(url).header("User-Agent", WEB_USER_AGENT).signedIn(login, YtClient.MUSIC.origin).build()
        }

        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        /** Zufällige Wiedergabe-ID, 16 Zeichen */
        fun cpn(): String = SecureRandom().let { r -> String(CharArray(16) { ALPHABET[r.nextInt(ALPHABET.length)] }) }
    }
}
