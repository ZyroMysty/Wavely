package app.wavely.android.youtube

import app.wavely.android.core.model.Track
import kotlinx.serialization.Serializable

/** Playlist oder Album als Kachel */
@Serializable
data class YtCollection(
    val id: String,
    /** "playlist" | "album" */
    val kind: String,
    val title: String,
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    /** Eigene Playlist, zu der man Songs hinzufügen kann */
    val editable: Boolean = false,
    /** Alben: Single oder EP */
    val single: Boolean = false,
    /** Alben: Erscheinungsjahr, falls es dabeisteht */
    val year: Int? = null,
)

data class YtCollectionDetail(val info: YtCollection, val tracks: List<Track>)

@Serializable
data class YtArtistCard(val id: String, val name: String, val imageUrl: String? = null)

data class YtArtist(
    val id: String,
    val name: String,
    val imageUrl: String?,
    val description: String?,
    /** Beliebte Songs */
    val tracks: List<Track>,
    val albums: List<YtCollection>,
    val singles: List<YtCollection>,
    val playlists: List<YtCollection>,
    val similar: List<YtArtistCard>,
    /** Playlist mit allen Songs */
    val allSongsPlaylistId: String?,
)

data class YtSearch(
    val tracks: List<Track>,
    val albums: List<YtCollection>,
    val artists: List<YtArtistCard>,
    val playlists: List<YtCollection>,
) {
    val isEmpty get() = tracks.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty()
}

data class YtLibrary(val playlists: List<YtCollection>, val albums: List<YtCollection>)

data class YtAccount(val name: String?, val handle: String?, val photoUrl: String?)

data class YtHome(val top: List<Track>, val trending: List<Track>, val artists: List<YtArtistCard>, val newAlbums: List<YtCollection>)

/** Stimmung ([mood]) oder Genre; [params] führt zu den Playlists dazu */
data class YtMood(val name: String, val params: String, val mood: Boolean)

data class YtLyrics(val text: String, val source: String)

/** Sonder-ID für „Musik, die ich mag“ */
const val LIKED_ID = "LM"
