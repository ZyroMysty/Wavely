package app.wavely.android.youtube

import android.util.Log
import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WEB_USER_AGENT
import app.wavely.android.core.WavelyException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod

/** Adresse der Audiodatei eines Songs */
data class YtStream(
    val url: String,
    val mime: String?,
    /** kbit/s */
    val bitrate: Int,
    val fetchedAt: Long,
    /** Einstellung, für die sie geholt wurde */
    val quality: String = "high",
    /** Mit Anmeldung geholt (Premium oder ab 18) */
    val signedIn: Boolean = false,
) {
    /** Dieselbe Datei wie [other], nur mit neuer Adresse? */
    fun sameFile(other: YtStream) = mime == other.mime && bitrate == other.bitrate

    /** Die Adresse gilt nur für die App, für die YouTube sie ausgestellt hat – sonst kommt HTTP 403 */
    val userAgent: String
        get() = if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) YoutubeParsingHelper.getVisionOsUserAgent(null) else WEB_USER_AGENT
}

/**
 * Stream-Adressen über NewPipeExtractor (am PC macht das yt-dlp). Adressen gelten ein paar Stunden
 * und werden so lange gemerkt.
 */
class YtStreams(
    private val http: OkHttpClient,
    /** Für Premium und Songs ab 18; ohne gibt es nur, was ohne Anmeldung geht */
    private val account: AccountStreams? = null,
    private val quality: () -> String,
) {
    private val cache = ConcurrentHashMap<String, YtStream>()
    /** Wer dieselbe Adresse braucht, wartet auf die laufende Anfrage, statt eine zweite zu starten */
    private val loading = ConcurrentHashMap<String, Mutex>()

    /** Premium ging nicht: bis dahin wie „Hoch“ weitermachen */
    @Volatile
    private var premiumAfter: Long? = null

    /**
     * [refresh]: Die bisherige Adresse wurde abgelehnt. [start]: Der Song beginnt; nur dann gilt eine
     * geänderte Qualität, mitten im Song muss es dieselbe Datei bleiben.
     */
    suspend fun get(id: String, refresh: Boolean = false, start: Boolean = true): YtStream {
        val asked = System.nanoTime()
        val old = cache[id]
        if (refresh && old != null && old.signedIn && old.quality == "premium") pausePremium()
        val wanted = if (start) quality() else old?.quality ?: quality()
        fun usable(s: YtStream) = when {
            refresh -> s.fetchedAt - asked > 0
            s.quality != wanted && !(wanted == "premium" && !premiumReady()) -> false
            else -> System.nanoTime() - s.fetchedAt < MAX_AGE
        }
        cache[id]?.takeIf(::usable)?.let { return it }
        return loading.getOrPut(id) { Mutex() }.withLock {
            cache[id]?.takeIf(::usable) ?: extract(id, wanted).also {
                cache[id] = it
                loading.remove(id)
            }
        }
    }

    /** Vorab holen, damit der Song später sofort startet; Fehler zeigen sich erst beim Abspielen */
    suspend fun prefetch(id: String) {
        try {
            get(id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun premiumReady() = account?.loggedIn == true && premiumAfter?.let { System.nanoTime() - it > 0 } != false

    private fun pausePremium() {
        premiumAfter = System.nanoTime() + PREMIUM_PAUSE
    }

    private suspend fun extract(id: String, quality: String): YtStream {
        if (quality == "premium" && premiumReady()) {
            try {
                account!!.premium(id)?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Wavely", "Premium", e)
                pausePremium()
            }
        }
        return try {
            // „premium“ merken: Diesen Song gibt es nicht besser
            open(id, quality).copy(quality = quality)
        } catch (e: WavelyException) {
            if (e.reason != Cause.AGE_RESTRICTED || account?.loggedIn != true) throw e
            account.ageRestricted(id, quality)
        }
    }

    private suspend fun open(id: String, quality: String): YtStream = try {
        val streams = runInterruptible(Dispatchers.IO) {
            setup(http)
            val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$id")
            extractor.fetchPage()
            extractor.audioStreams
        }
        pick(streams, quality) ?: throw WavelyException(Cause.UNAVAILABLE, "Keine Tonspur gefunden")
    } catch (e: AgeRestrictedContentException) {
        throw WavelyException(Cause.AGE_RESTRICTED, "Ab 18", e)
    } catch (e: SignInConfirmNotBotException) {
        throw WavelyException(Cause.REFUSED, "YouTube verlangt eine Bestätigung", e)
    } catch (e: ReCaptchaException) {
        throw WavelyException(Cause.REFUSED, "YouTube verlangt ein Captcha", e)
    } catch (e: ContentNotAvailableException) {
        // Auch „ab 18“ und „kein Bot“ kommen oft nur als Text
        val reason = Problem.classify(e.message.orEmpty()).takeIf { it == Cause.AGE_RESTRICTED || it == Cause.REFUSED }
        throw WavelyException(reason ?: Cause.UNAVAILABLE, e.message ?: "Nicht verfügbar", e)
    }

    companion object {
        private const val MAX_AGE = 4L * 60 * 60 * 1_000_000_000
        private const val PREMIUM_PAUSE = 30L * 60 * 1_000_000_000

        /** „low“: etwa 64 kbit, sonst die beste (am liebsten Opus, wie am PC) */
        fun choose(streams: List<YtStream>, quality: String): YtStream? {
            val low = streams.filter { it.bitrate in 1..80 }.maxByOrNull { it.bitrate }
            val best = streams.maxWithOrNull(compareBy({ it.bitrate / 32 }, { it.mime == "audio/webm" }))
            return (if (quality == "low") low else null) ?: best
        }

        private fun pick(streams: List<AudioStream>, quality: String) = choose(
            streams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .map { YtStream(it.content, it.format?.mimeType, it.averageBitrate, System.nanoTime()) },
            quality,
        )

        private var ready = false

        @Synchronized
        private fun setup(http: OkHttpClient) {
            if (ready) return
            NewPipe.init(NewPipeDownloader(http), Localization("de", "DE"), ContentCountry("DE"))
            ready = true
        }
    }
}

private class NewPipeDownloader(private val http: OkHttpClient) : Downloader() {
    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder().url(request.url())
            .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
            .header("User-Agent", WEB_USER_AGENT)
        request.headers().forEach { (name, values) ->
            builder.removeHeader(name)
            values.forEach { builder.addHeader(name, it) }
        }
        http.newCall(builder.build()).execute().use { response ->
            if (response.code == 429) throw ReCaptchaException("YouTube verlangt ein Captcha", request.url())
            return Response(response.code, response.message, response.headers.toMultimap(), response.body.string(), response.request.url.toString())
        }
    }
}
