package app.wavely.android.feature.offline

import android.util.Log
import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.player.ChunkedStream
import app.wavely.android.youtube.YtStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request

/** Lädt die wartenden Songs aus [Offline] herunter, zwei gleichzeitig; angestoßen vom [OfflineWorker] */
class Downloader(
    private val offline: Offline,
    private val http: OkHttpClient,
    private val videoId: suspend (Track) -> String,
    private val stream: suspend (id: String, refresh: Boolean) -> YtStream,
    /** Song geht endgültig nicht */
    private val onFailed: (OfflineTrack, Cause) -> Unit,
) {
    /** Laufende Downloads: ID → Anteil (0 bis 1) */
    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    enum class Outcome { DONE, RETRY, FULL }

    /** Nie zwei Durchläufe gleichzeitig: sie schrieben in dieselben Dateien */
    private val turn = Mutex()
    private val gate = Any()
    private val busy = HashSet<String>()
    private val attempts = ConcurrentHashMap<String, Int>()

    /** `true`, wenn gerade ein Durchlauf arbeitet, der neu Vorgemerktes noch mitnimmt */
    fun takesMore() = synchronized(gate) { _running.value }

    suspend fun run(): Outcome = turn.withLock {
        val later = HashSet<String>()
        var outcome = Outcome.DONE
        fun next(): OfflineTrack? = synchronized(gate) {
            val t = if (outcome == Outcome.FULL) null else offline.value.pending.firstOrNull { it.id !in busy && it.id !in later }
            if (t != null) busy += t.id
            // Unter derselben Sperre abmelden, sonst bliebe ein jetzt vorgemerkter Song liegen
            if (t == null && busy.isEmpty()) _running.value = false
            t
        }
        synchronized(gate) { _running.value = true }
        try {
            coroutineScope {
                repeat(PARALLEL) {
                    launch {
                        while (true) {
                            val t = next() ?: break
                            try {
                                download(t)
                                attempts -= t.id
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                Log.w("Wavely", "Offline speichern: ${t.id}", e)
                                val cause = Problem.classify(e)
                                when {
                                    offline.freeBytes < RESERVE -> outcome = Outcome.FULL
                                    !cause.retryable || (!cause.temporary && attempts.merge(t.id, 1, Int::plus)!! >= 3) -> {
                                        offline.change { it.removeTrack(t.id) }
                                        onFailed(t, cause)
                                    }
                                    else -> {
                                        synchronized(gate) { later += t.id }
                                        if (outcome == Outcome.DONE) outcome = Outcome.RETRY
                                    }
                                }
                            } finally {
                                _progress.update { it - t.id }
                                synchronized(gate) { busy -= t.id }
                            }
                        }
                    }
                }
            }
            saveCovers()
        } finally {
            synchronized(gate) {
                busy.clear()
                _running.value = false
            }
        }
        outcome
    }

    private suspend fun download(t: OfflineTrack) {
        offline.finished(t.id)?.let { return finish(t.id, it) }
        if (offline.freeBytes < RESERVE) throw IOException("Speicher voll")
        val video = t.downloadId ?: videoId(t.track).also { found -> offline.change { it.update(t.id) { x -> x.copy(downloadId = found) } } }
        val first = stream(video, false)
        val part = offline.part(t.id)
        // Weiter geht es nur in genau derselben Datei; sonst von vorn
        if (t.total == 0L || t.format != first.key || part.length() > t.total) part.delete()
        val file = runInterruptible(Dispatchers.IO) { fetch(t, video, first, part) } ?: return
        finish(t.id, file)
    }

    private fun fetch(t: OfflineTrack, video: String, first: YtStream, part: File): File? {
        val source = ChunkedStream(http) { refresh ->
            val address = if (refresh) runBlocking { stream(video, true) } else runBlocking { stream(video, false) }
            if (address.key != first.key) throw WavelyException(Cause.SERVICE_DOWN, "YouTube liefert inzwischen eine andere Tonspur")
            address
        }
        try {
            var done = part.length()
            if (done == 0L || done < t.total) {
                val total = done + source.open(done)
                if (done > 0 && total != t.total) {
                    part.delete()
                    throw WavelyException(Cause.SERVICE_DOWN, "Die Datei hat sich geändert")
                }
                offline.change { it.update(t.id) { x -> x.copy(total = total, format = first.key) } }
                FileOutputStream(part, true).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var shown = -1
                    while (done < total) {
                        // Inzwischen entfernt
                        if (t.id !in offline.value.tracks) return null.also { part.delete() }
                        val n = source.read(buffer, 0, buffer.size)
                        if (n < 0) throw IOException("unexpected end of stream")
                        out.write(buffer, 0, n)
                        done += n
                        val percent = (done * 100 / total).toInt()
                        if (percent != shown) _progress.update { it + (t.id to percent / 100f) }
                        shown = percent
                    }
                    out.fd.sync()
                }
            }
        } finally {
            source.close()
        }
        val file = offline.target(t.id, if (first.mime?.contains("webm") == true) "webm" else "m4a")
        if (!part.renameTo(file)) throw IOException("Datei ließ sich nicht umbenennen")
        return file
    }

    private fun finish(id: String, file: File) {
        offline.change { it.update(id) { t -> t.copy(path = file.name, total = 0, format = null) } }
        if (id !in offline.value.tracks) file.delete()
    }

    /** Cover zu allem Gespeicherten; klappt eins nicht, wird es beim nächsten Mal geholt */
    private suspend fun saveCovers() {
        for ((url, file) in offline.missingCovers()) try {
            runInterruptible(Dispatchers.IO) {
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    val tmp = File(file.path + ".tmp")
                    tmp.outputStream().use { r.body.byteStream().copyTo(it) }
                    if (tmp.renameTo(file)) offline.coverSaved(file)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w("Wavely", "Cover speichern", e)
        }
    }

    /** Kennzeichnet die Tonspur: Nur gleiche lassen sich aneinanderhängen */
    private val YtStream.key get() = "$mime@$bitrate"

    companion object {
        private const val PARALLEL = 2

        /** So viel Speicher bleibt immer frei */
        private const val RESERVE = 100L * 1024 * 1024
    }
}
