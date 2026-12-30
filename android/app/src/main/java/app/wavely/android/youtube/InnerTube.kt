package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.WEB_USER_AGENT
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Anfragen an die Schnittstelle der YouTube-Music-Webseite (Client „WEB_REMIX“, wie RustyPipe am PC) */
class InnerTube(private val http: OkHttpClient, private val cookies: () -> YtCookies?) {
    @Volatile
    private var visitorData: String? = null

    /** [auth]: mit Anmeldung; wirft [LoginExpiredException], wenn YouTube sie nicht (mehr) anerkennt */
    suspend fun request(endpoint: String, auth: Boolean = false, body: JsonObjectBuilder.() -> Unit): JsonObject = withContext(Dispatchers.IO) {
        val login = if (auth) cookies() ?: throw LoginExpiredException() else null
        val version = clientVersion()
        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", version)
                    put("platform", "DESKTOP")
                    put("originalUrl", "$ORIGIN/")
                    put("hl", "de")
                    put("gl", "DE")
                    val zone = TimeZone.getDefault()
                    put("timeZone", zone.id)
                    put("utcOffsetMinutes", zone.getOffset(System.currentTimeMillis()) / 60_000)
                    visitorData?.let { put("visitorData", it) }
                }
                putJsonObject("user") { put("lockedSafetyMode", false) }
            }
            body()
        }
        val request = Request.Builder()
            .url("$ORIGIN/youtubei/v1/$endpoint".toHttpUrl().newBuilder().addQueryParameter("prettyPrint", "false").build())
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", version)
            // Ohne Anmeldung: Zustimmungsseite überspringen
            .header("Cookie", login?.cookie ?: "SOCS=CAISAiAD")
            .apply {
                visitorData?.let { header("X-Goog-Visitor-Id", it) }
                if (login != null) {
                    login.authorization(ORIGIN)?.let { header("Authorization", it) }
                    header("X-Origin", ORIGIN)
                    header("X-Goog-AuthUser", login.sessionIndex)
                    login.pageId?.let { header("X-Goog-PageId", it) }
                }
            }
            .post(AppJson.encodeToString(JsonObject.serializer(), payload).toRequestBody("application/json".toMediaType()))
            .build()

        val response = http.fetch(request)
        if (login != null && response.code == 401) throw LoginExpiredException()
        if (!response.ok) throw httpError(response.code)
        val json = runCatching { AppJson.parseToJsonElement(response.body) as JsonObject }
            .getOrElse { throw WavelyException(Cause.SERVICE_DOWN, "YouTube hat keine gültige Antwort geschickt", it) }
        if (login != null && YtParser.signedOut(json)) throw LoginExpiredException()
        if (login == null) json.str("responseContext", "visitorData")?.let { visitorData = it }
        json
    }

    companion object {
        const val ORIGIN = "https://music.youtube.com"

        /** YouTube Music benennt seine Web-Versionen nach dem Datum */
        private fun clientVersion() = "1." + LocalDate.now(ZoneOffset.UTC).minusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE) + ".01.00"

        fun httpError(code: Int): WavelyException = WavelyException(
            when (code) {
                401 -> Cause.LOGIN_EXPIRED
                403, 429 -> Cause.REFUSED
                404, 410 -> Cause.UNAVAILABLE
                in 500..599 -> Cause.SERVICE_DOWN
                else -> Cause.OTHER
            },
            "YouTube antwortete mit HTTP $code",
        )
    }
}
