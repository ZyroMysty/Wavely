package app.wavely.android.feature.offline

import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Gespeicherter oder wartender Song; Felder wie `OfflineTrack` in `native/src/offline.rs` */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OfflineTrack(
    val id: String = "",
    val title: String = "",
    val artist: String? = null,
    val album: String? = null,
    val duration: Double = 0.0,
    val artworkUrl: String? = null,
    val url: String? = null,
    /** Dateiname im Offline-Ordner (leer, solange der Song noch nicht ganz da ist) */
    val path: String = "",
    /** Einzeln gespeichert (nicht nur als Teil einer Playlist) */
    val pinned: Boolean = false,
    val source: String? = null,
    /** YouTube-Video, das heruntergeladen wird (bei Songs anderer Dienste die gefundene Zuordnung) */
    val downloadId: String? = null,
    // Nur am Handy
    @EncodeDefault(EncodeDefault.Mode.NEVER) val artists: List<ArtistRef> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val albumId: String? = null,
    /** Angefangener Download: Größe und Tonspur, damit er später genau dort weitergeht */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val total: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val format: String? = null,
) {
    val done get() = path.isNotEmpty()

    val track get() = Track(source ?: Track.YOUTUBE, id, title, artist, artists, album, albumId, duration, artworkUrl, url)

    companion object {
        fun of(t: Track, pinned: Boolean) =
            OfflineTrack(t.id, t.title, t.artist, t.album, t.duration, t.artworkUrl, t.url, pinned = pinned, source = t.source, artists = t.artists, albumId = t.albumId)
    }
}

/** Als Ganzes gespeicherte Playlist oder Album */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OfflineCollection(
    val id: String = "",
    /** "album" | "playlist" | [WAVELY] */
    val kind: String = "",
    val title: String = "",
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    val trackIds: List<String> = emptyList(),
    /** Einzeln entfernt oder nicht verfügbar: beim Auffrischen nicht wieder laden (nur am Handy) */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val skipped: List<String> = emptyList(),
) {
    companion object {
        /** Wavely-Playlist: neue Songs darin werden von selbst mitgespeichert */
        const val WAVELY = "wavely"
    }
}

/** Verzeichnis (`offline/index.json`). Unveränderlich: jede Aktion liefert den neuen Stand. */
@Serializable
data class OfflineIndex(val tracks: Map<String, OfflineTrack> = emptyMap(), val collections: List<OfflineCollection> = emptyList()) {
    /** IDs der fertigen Songs */
    @Transient
    val done: Set<String> = tracks.values.filter { it.done }.mapTo(HashSet()) { it.id }

    /** Noch zu laden, in der Reihenfolge des Speicherns */
    val pending get() = tracks.values.filter { !it.done }

    fun collection(id: String) = collections.firstOrNull { it.id == id }

    fun tracksOf(c: OfflineCollection) = c.trackIds.mapNotNull(tracks::get)

    /** Songs vormerken; mit [collection] als Ganzes, sonst einzeln */
    fun save(list: List<Track>, collection: OfflineCollection? = null): OfflineIndex {
        val next = LinkedHashMap(tracks)
        for (t in list) {
            val known = next[t.id]
            if (known == null) next[t.id] = OfflineTrack.of(t, pinned = collection == null)
            else if (collection == null) next[t.id] = known.copy(pinned = true)
        }
        if (collection == null) return copy(tracks = next)
        val saved = collection.copy(trackIds = list.map { it.id }.distinct())
        return copy(tracks = next, collections = collections.filter { it.id != saved.id } + saved).cleaned()
    }

    /** Gespeicherte Wavely-Playlist auffrischen (Songs dazugekommen, entfernt, umgeordnet) */
    fun refresh(id: String, title: String, artwork: String?, list: List<Track>): OfflineIndex {
        val c = collection(id) ?: return this
        val wanted = list.filter { it.id !in c.skipped }
        if (c.title == title && c.artworkUrl == artwork && c.trackIds == wanted.map { it.id }.distinct()) return this
        return save(wanted, c.copy(title = title, artworkUrl = artwork))
    }

    fun update(id: String, change: (OfflineTrack) -> OfflineTrack) = tracks[id]?.let { copy(tracks = tracks + (id to change(it))) } ?: this

    fun removeTrack(id: String) = copy(
        tracks = tracks - id,
        collections = collections.map { if (id in it.trackIds) it.copy(trackIds = it.trackIds - id, skipped = it.skipped + id) else it },
    )

    fun removeCollection(id: String) = copy(collections = collections.filter { it.id != id }).cleaned()

    /** Wartende Songs verwerfen */
    fun dropPending() = pending.fold(this) { index, t -> index.removeTrack(t.id) }

    /** Ohne Songs, die weder einzeln noch als Teil einer Playlist gespeichert sind */
    private fun cleaned(): OfflineIndex {
        val used = collections.flatMapTo(HashSet()) { it.trackIds }
        return copy(tracks = tracks.filterValues { it.pinned || it.id in used })
    }
}
