package app.wavely.android.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.youtube.InnerTube
import app.wavely.android.youtube.YtStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Woher die Audiodaten eines Songs kommen */
sealed interface AudioSource {
    data class LocalFile(val file: File) : AudioSource

    /** Adresse holen; `refresh` verlangt eine neue (die alte wurde abgelehnt), `start`: der Song beginnt von vorn */
    class Stream(val get: suspend (refresh: Boolean, start: Boolean) -> YtStream) : AudioSource
}

/** Der Song steckt in der Adresse; welche Datei oder welcher Stream es wird, entscheidet sich erst beim Laden */
internal fun trackUri(track: Track): Uri =
    Uri.Builder().scheme("wavely").authority("track").appendQueryParameter("t", AppJson.encodeToString(Track.serializer(), track)).build()

internal fun trackOf(uri: Uri): Track? =
    uri.getQueryParameter("t")?.let { runCatching { AppJson.decodeFromString(Track.serializer(), it) }.getOrNull() }

/** Datenquelle für ExoPlayer: löst den Song auf und liest dann Datei oder YouTube-Stream */
@OptIn(UnstableApi::class)
class TrackDataSource(private val http: OkHttpClient, private val resolve: suspend (Track) -> AudioSource) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var started = false
    private var file: FileDataSource? = null
    private var stream: ChunkedStream? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        spec = dataSpec
        val length = try {
            val track = trackOf(dataSpec.uri) ?: throw WavelyException(Cause.UNAVAILABLE, "Unbekannte Quelle")
            when (val source = runBlocking { resolve(track) }) {
                is AudioSource.LocalFile -> {
                    val f = FileDataSource().also { file = it }
                    f.open(dataSpec.buildUpon().setUri(Uri.fromFile(source.file)).build())
                }
                is AudioSource.Stream -> {
                    val s = ChunkedStream(http) { refresh -> runBlocking { source.get(refresh, dataSpec.position == 0L) } }.also { stream = it }
                    val rest = s.open(dataSpec.position)
                    if (dataSpec.length == C.LENGTH_UNSET.toLong()) rest else minOf(rest, dataSpec.length)
                }
            }
        } catch (e: InterruptedException) {
            // Laden abgebrochen (weitergeschaltet)
            throw InterruptedIOException().apply { initCause(e) }
        }
        started = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = try {
            file?.read(buffer, offset, length) ?: stream!!.read(buffer, offset, length)
        } catch (e: InterruptedException) {
            throw InterruptedIOException().apply { initCause(e) }
        }
        if (read > 0) bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        try {
            file?.close()
        } finally {
            file = null
            stream?.close()
            stream = null
            spec = null
            // Nach einem gescheiterten open() nicht: ExoPlayer stürzt sonst ab und verdeckt den eigentlichen Fehler
            if (started) {
                started = false
                transferEnded()
            }
        }
    }

    class Factory(private val http: OkHttpClient, private val resolve: suspend (Track) -> AudioSource) : DataSource.Factory {
        override fun createDataSource() = TrackDataSource(http, resolve)
    }
}

/**
 * Liest einen YouTube-Stream in Stücken: Ganze Dateien am Stück drosselt oder verweigert YouTube.
 * Abgelehnte Adressen werden erneuert, abgebrochene Verbindungen wiederholt (wie `Ytm::fetch` am PC).
 */
class ChunkedStream(private val http: OkHttpClient, private val address: (refresh: Boolean) -> YtStream) {
    private var position = 0L
    private var total = -1L
    private var chunkEnd = 0L
    private var response: Response? = null
    private var body: InputStream? = null
    private var file: YtStream? = null

    @Volatile
    private var call: Call? = null

    /** Liefert die Zahl der Bytes ab [start] */
    fun open(start: Long): Long {
        position = start
        nextChunk()
        return (total - start).coerceAtLeast(0)
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var drops = 0
        while (true) {
            if (total in 0..position) return -1
            try {
                if (body == null) nextChunk()
                val n = body!!.read(buffer, offset, minOf(length.toLong(), chunkEnd - position).toInt())
                if (n <= 0) throw IOException("unexpected end of stream")
                position += n
                if (position >= chunkEnd) closeChunk()
                return n
            } catch (e: WavelyException) {
                throw e
            } catch (e: InterruptedIOException) {
                // Zeitüberschreitung ist auch eine, die darf man wiederholen
                closeChunk()
                if (e !is java.net.SocketTimeoutException || ++drops >= 3) throw e
            } catch (e: IOException) {
                // Mitten im Stück abgebrochen: ab hier neu anfordern
                closeChunk()
                if (++drops >= 3) throw e
                Thread.sleep(300)
            }
        }
    }

    private fun nextChunk() {
        var refused = 0
        var dropped = 0
        var refresh = false
        while (true) {
            val stream = address(refresh)
            refresh = false
            // Andere Datei (z. B. Premium abgelehnt): Mitten im Song geht das nicht, der Player lädt ihn neu
            if (position > 0 && file?.sameFile(stream) == false) throw WavelyException(Cause.REFUSED, "Andere Tonspur")
            file = stream
            val end = if (total > 0) minOf(position + CHUNK, total) else position + CHUNK
            val request = Request.Builder().url(stream.url)
                .header("User-Agent", stream.userAgent)
                .header("Range", "bytes=$position-${end - 1}")
                .build()
            val r = try {
                http.newCall(request).also { call = it }.execute()
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                // Erst dieselbe Adresse nochmal, dann eine frische (führt meist zu einem anderen Server)
                if (++dropped == 3) throw e
                refresh = dropped == 2
                Thread.sleep(300)
                continue
            }
            if (r.code == 403 || r.code == 410) {
                r.close()
                if (++refused == 3) throw WavelyException(Cause.REFUSED, "YouTube hat den Song nicht freigegeben (HTTP ${r.code})")
                refresh = true
                continue
            }
            if (r.code == 416) {
                r.close()
                total = position
                return
            }
            if (!r.isSuccessful) {
                r.close()
                throw InnerTube.httpError(r.code)
            }
            total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: (position + r.body.contentLength())
            chunkEnd = minOf(end, total)
            response = r
            body = r.body.byteStream()
            return
        }
    }

    private fun closeChunk() {
        body = null
        response?.close()
        response = null
    }

    fun close() {
        call?.cancel()
        closeChunk()
    }

    companion object {
        const val CHUNK = 512L * 1024
    }
}
