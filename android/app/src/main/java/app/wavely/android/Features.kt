package app.wavely.android

import app.wavely.android.account.AccountFeature
import app.wavely.android.core.Feature
import app.wavely.android.feature.browse.BrowseFeature
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.home.HomeFeature
import app.wavely.android.feature.library.LibraryFeature
import app.wavely.android.feature.lyrics.LyricsFeature
import app.wavely.android.feature.offline.OfflineFeature
import app.wavely.android.feature.playlists.PlaylistsFeature
import app.wavely.android.feature.points.PointsFeature
import app.wavely.android.feature.profile.ProfileFeature
import app.wavely.android.feature.recap.RecapFeature
import app.wavely.android.feature.search.SearchFeature
import app.wavely.android.feature.settings.SettingsFeature
import app.wavely.android.feature.sharedplaylists.SharedPlaylistsFeature
import app.wavely.android.feature.sync.SyncFeature
import app.wavely.android.feature.together.TogetherFeature
import app.wavely.android.youtube.YouTubeFeature

/**
 * Alle Funktionen, in der Reihenfolge der Profilseite. Die noch leeren sind schon eingetragen, damit
 * diese Datei beim Ausbauen nicht angefasst werden muss.
 */
val features: List<Feature> = listOf(
    HomeFeature, SearchFeature, LibraryFeature, ProfileFeature, BrowseFeature,
    AccountFeature, YouTubeFeature, PlaylistsFeature,
    // Punkte vor allem, was welche vergibt
    PointsFeature, RecapFeature, FriendsFeature, TogetherFeature, SharedPlaylistsFeature,
    LyricsFeature, OfflineFeature, SyncFeature,
    SettingsFeature,
)
