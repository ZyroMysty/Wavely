package app.wavely.android

import app.wavely.android.account.AccountFeature
import app.wavely.android.core.Feature
import app.wavely.android.core.model.Track
import app.wavely.android.feature.browse.BrowseFeature
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.home.HomeFeature
import app.wavely.android.feature.library.LibraryFeature
import app.wavely.android.feature.lyrics.LyricsFeature
import app.wavely.android.feature.offline.OfflineFeature
import app.wavely.android.feature.playlists.PlaylistsFeature
import app.wavely.android.feature.playlists.playlists
import app.wavely.android.feature.points.PointsFeature
import app.wavely.android.feature.profile.ProfileFeature
import app.wavely.android.feature.recap.RecapFeature
import app.wavely.android.feature.search.SearchFeature
import app.wavely.android.feature.settings.SettingsFeature
import app.wavely.android.feature.sharedplaylists.FriendsLink
import app.wavely.android.feature.sharedplaylists.SharedPlaylistsFeature
import app.wavely.android.feature.sync.SyncFeature
import app.wavely.android.feature.together.TogetherFeature
import app.wavely.android.youtube.YouTubeFeature
import kotlinx.coroutines.launch

/**
 * Alle Funktionen, in der Reihenfolge der Profilseite. In derselben Reihenfolge werden sie gestartet: Wer
 * andere schon in `start` braucht, steht hinter ihnen.
 */
val features: List<Feature> = listOf(
    HomeFeature, SearchFeature, LibraryFeature, ProfileFeature, BrowseFeature,
    AccountFeature, YouTubeFeature, PlaylistsFeature,
    // Punkte vor allem, was welche vergibt
    PointsFeature, RecapFeature, FriendsFeature, TogetherFeature, SharedPlaylistsFeature,
    LyricsFeature, OfflineFeature, SyncFeature,
    SettingsFeature,
)

/** Was Funktionen voneinander wissen müssen, nachdem alle gestartet sind */
fun connectFeatures(graph: AppGraph) {
    val (points, friends) = PointsFeature.points to FriendsFeature.service
    points.togetherWithOthers = { TogetherFeature.service.withOthers() }
    graph.scope.launch {
        friends.sent.collect { sent ->
            sent.track?.let { points.songSent(sent.uid, it) }
            sent.playlist?.let { points.playlistSent(sent.uid, it) }
        }
    }
    val save = { name: String, tracks: List<Track> ->
        graph.playlists.create(name, tracks)
        graph.messages.show("Playlist „$name“ erstellt")
    }
    RecapFeature.savePlaylist = save
    friends.savePlaylist = save
    friends.answerShared = { message, accept -> FriendsLink.invitation(message)?.let { SharedPlaylistsFeature.answer(graph, null, it, accept) } }
}
