package app.wavely.android.feature.offline

import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.ui.sizedImage
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Offline-Songs: Verzeichnis und Dateien im Ordner `offline/` (wie `native/src/offline.rs`). Geladen wird
 * im [Downloader]; was angefangen ist, liegt als `….part` daneben und geht beim nächsten Mal weiter.
 */
class Offline(
    private val files: JsonFiles,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val messages: Messages,
    private val online: () -> Boolean,
    /** Es gibt etwas zu laden */
    private val load: () -> Unit,
) {
    private val dir = files.file("offline")
    private val covers = File(dir, "covers")
    private val _state = MutableStateFlow(read())
    val state: StateFlow<OfflineIndex> = _state.asStateFlow()
    val value: OfflineIndex get() = _state.value

    /** Vorhandene Cover (Dateinamen), damit beim Anzeigen niemand auf den Speicher warten muss */
    @Volatile
    private var coverNames: Set<String> = emptySet()
    private val saveLock = Any()

    init {
        covers.mkdirs()
        coverNames = covers.list().orEmpty().toSet()
        scope.launch(io) { sweep() }
    }

    private fun read(): OfflineIndex {
        val index = files.read<OfflineIndex>(FILE) ?: OfflineIndex()
        // Fehlt die Datei, wird der Song neu geladen
        return index.copy(tracks = index.tracks.mapValues { (_, t) -> if (t.done && !File(dir, t.path).exists()) t.copy(path = "", total = 0) else t })
    }

    @Synchronized
    fun change(change: (OfflineIndex) -> OfflineIndex) {
        val before = _state.value
        val after = change(before)
        if (after == before) return
        _state.value = after
        scope.launch(io) {
            synchronized(saveLock) { files.write(FILE, _state.value) }
            if (before.tracks.keys.any { it !in after.tracks }) sweep()
        }
    }

    /** Dateien löschen, die zu keinem Song (mehr) gehören */
    @Synchronized
    private fun sweep() {
        val index = _state.value
        val names = index.tracks.keys.mapTo(HashSet(), ::fileName)
        dir.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith("index.json") && it.name.substringBeforeLast('.') !in names }.forEach { it.delete() }
        val used = (index.tracks.values.map { it.artworkUrl } + index.collections.map { it.artworkUrl }).mapNotNullTo(HashSet(), ::coverName)
        covers.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
        coverNames = coverNames intersect used
    }

    // --- Befehle ------------------------------------------------------------------------

    /** Songs offline speichern; mit [collection] die Playlist bzw. das Album als Ganzes */
    fun save(tracks: List<Track>, collection: OfflineCollection? = null, waiting: Boolean = false) {
        change { it.save(tracks, collection) }
        val missing = tracks.map { it.id }.distinct().count { it !in value.done }
        val songs = if (missing == 1) "1 Song wird" else "$missing Songs werden"
        messages.show(if (missing == 0) "Offline gespeichert" else if (waiting) "$songs gespeichert, sobald du im WLAN bist" else "$songs offline gespeichert…")
        if (missing > 0) load()
    }

    fun refresh(id: String, title: String, artwork: String?, tracks: List<Track>) {
        change { it.refresh(id, title, artwork, tracks) }
        if (value.pending.isNotEmpty()) load()
    }

    fun clear() = change { OfflineIndex() }

    // --- Dateien ------------------------------------------------------------------------

    fun file(track: Track): File? = value.tracks[track.id]?.takeIf { it.done && it.track.source == track.source }?.let { File(dir, it.path) }?.takeIf { it.exists() }

    fun part(id: String) = File(dir, fileName(id) + ".part")

    /** Fertig geladen, aber noch nicht eingetragen (App mittendrin beendet) */
    fun finished(id: String): File? = dir.listFiles()?.firstOrNull { it.nameWithoutExtension == fileName(id) && it.extension != "part" }

    fun target(id: String, extension: String) = File(dir, fileName(id) + "." + extension)

    val freeBytes: Long get() = dir.usableSpace

    fun usedBytes(): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun cover(url: String): File? = coverName(url)?.takeIf { it in coverNames }?.let { File(covers, it) }

    /** Bilder, die noch fehlen: Adresse → Datei */
    fun missingCovers(): Map<String, File> = (value.tracks.values.filter { it.done }.map { it.artworkUrl } + value.collections.map { it.artworkUrl })
        .filterNotNull().filter { it.startsWith("http") && cover(it) == null }.associate { sizedImage(it, COVER)!! to File(covers, coverName(it)!!) }

    fun coverSaved(file: File) {
        coverNames = coverNames + file.name
    }

    /** Ohne Internet nur, was gespeichert ist (falls überhaupt etwas davon gespeichert ist) */
    fun playable(tracks: List<Track>): List<Track> = if (online()) tracks else tracks.filter { it.id in value.done }.ifEmpty { tracks }

    companion object {
        private const val FILE = "offline/index.json"
        private const val COVER = 720
        private val SAFE = Regex("[A-Za-z0-9_-]{1,64}")

        private fun hash(text: String) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /** IDs lokaler Songs sind Pfade und taugen nicht als Dateiname */
        fun fileName(id: String) = if (SAFE.matches(id)) id else hash(id)

        /** Dasselbe Bild in jeder Größe → derselbe Name */
        fun coverName(url: String?) = sizedImage(url, COVER)?.let(::hash)
    }
}
