package app.wavely.android.feature.lyrics

import app.wavely.android.BuildConfig
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.youtube.InnerTube
import app.wavely.android.youtube.YtLyrics
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Zeile eines mitlaufenden Songtexts; [at] in Sekunden */
data class LyricLine(val at: Double, val text: String)

data class Lyrics(
    /** Mit Zeitstempeln (leer = nur [plain]) */
    val lines: List<LyricLine>,
    val plain: String?,
    val source: String,
) {
    /** Zeile, die gerade gesungen wird (-1 = noch keine) */
    fun lineAt(seconds: Double): Int = lines.indexOfLast { it.at <= seconds }
}

/** Songtexte: zuerst LRCLIB (oft mit Zeitstempeln), sonst YouTube Music (wie `native/src/services/lyrics.rs`) */
class LyricsSource(
    private val http: OkHttpClient,
    /** Songtext von YouTube Music, falls LRCLIB nichts hat */
    private val youtube: suspend (Track) -> YtLyrics?,
    private val base: String = "https://lrclib.net/api",
) {
    @Serializable
    private data class Entry(
        val duration: Double? = null,
        val instrumental: Boolean = false,
        val plainLyrics: String? = null,
        val syncedLyrics: String? = null,
    ) {
        fun toLyrics(): Lyrics? {
            if (instrumental) return Lyrics(emptyList(), "♪ Instrumental ♪", SOURCE)
            val lines = parseLrc(syncedLyrics.orEmpty())
            val plain = plainLyrics?.takeIf { it.isNotBlank() }
            return if (lines.isEmpty() && plain == null) null else Lyrics(lines, plain, SOURCE)
        }
    }

    /** `null`: Zu dem Song gibt es keinen Text */
    suspend fun get(track: Track): Lyrics? {
        // Ist nur LRCLIB nicht erreichbar, hilft vielleicht YouTube
        var problem: Exception? = null
        try {
            fromLrclib(track)?.let { return it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = e
        }
        try {
            youtube(track)?.let { return Lyrics(emptyList(), it.text, it.source) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Kein passender Song bei YouTube heißt nur: kein Text
            if (e !is WavelyException || e.reason.temporary) problem = problem ?: e
        }
        problem?.let { throw it }
        return null
    }

    private suspend fun fromLrclib(track: Track): Lyrics? {
        val title = cleanTitle(track.title)
        val artist = firstArtist(track)
        // 1. Genauer Treffer (Titel, Künstler, Album, Länge)
        request(
            "get", "track_name" to title, "artist_name" to artist,
            "duration" to track.duration.takeIf { it > 0 }?.roundToLong()?.toString(), "album_name" to track.album,
        )?.let { AppJson.decodeFromString<Entry>(it).toLyrics() }?.let { return it }
        // 2. Suche: nur mit passender Länge, mitlaufende zuerst
        val found = request("search", "track_name" to title, "artist_name" to artist)?.let { AppJson.decodeFromString<List<Entry>>(it) }.orEmpty()
        return found.filter { e -> track.duration <= 0 || e.duration == null || abs(e.duration - track.duration) < 8 }
            .sortedBy { it.syncedLyrics.isNullOrBlank() }
            .firstNotNullOfOrNull { it.toLyrics() }
    }

    /** `null`: nicht gefunden */
    private suspend fun request(endpoint: String, vararg query: Pair<String, String?>): String? {
        val url = "$base/$endpoint".toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) } }.build()
        val response = http.fetch(Request.Builder().url(url).header("User-Agent", USER_AGENT).build())
        return when {
            response.ok -> response.body
            response.code in 400..499 && response.code != 429 -> null
            else -> throw InnerTube.httpError(response.code)
        }
    }

    companion object {
        private const val SOURCE = "LRCLIB"

        /** LRCLIB bittet darum, die App zu nennen */
        private const val USER_AGENT = "Wavely/${BuildConfig.VERSION_NAME} (Android-Musikplayer)"

        /** Zusätze wie „(feat. …)“ oder „[Official Video]“ stören die Suche */
        fun cleanTitle(title: String): String {
            val out = StringBuilder()
            var depth = 0
            for (c in title) when {
                c == '(' || c == '[' -> depth++
                (c == ')' || c == ']') && depth > 0 -> depth--
                depth == 0 -> out.append(c)
            }
            return out.toString().substringBefore(" - ").trim().ifEmpty { title }
        }

        fun firstArtist(track: Track): String =
            (track.artists.firstOrNull()?.name ?: track.artist.orEmpty()).split(',', '&').first().trim()

        private val STAMP = Regex("^\\s*\\[([^]]*)]")

        /** LRC-Text („[01:23.45] Zeile“), nach Zeit sortiert; eine Zeile darf mehrere Zeiten haben */
        fun parseLrc(lrc: String): List<LyricLine> = lrc.lines().flatMap { raw ->
            var rest = raw
            val times = mutableListOf<Double>()
            while (true) {
                val m = STAMP.find(rest) ?: break
                val (min, sec) = m.groupValues[1].split(':').takeIf { it.size == 2 }?.map { it.toDoubleOrNull() } ?: listOf(null, null)
                if (min != null && sec != null) times += min * 60 + sec
                rest = rest.substring(m.range.last + 1)
            }
            times.map { LyricLine(it, rest.trim()) }
        }.sortedBy { it.at }
    }
}
