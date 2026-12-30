package app.wavely.android.navigation

import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavHostController
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.youtube.YtCollection

/** Reiter der unteren Leiste */
enum class Tab(val route: String, val label: String, val icon: ImageVector) {
    HOME("home", "Start", Icons.Home),
    SEARCH("search", "Suche", Icons.Search),
    LIBRARY("library", "Bibliothek", Icons.Library),
    PROFILE("profile", "Profil", Icons.Person),
}

/** Menü zu einem Song; [extra] sind Einträge der Seite, von der aus es geöffnet wurde */
class TrackMenu(val track: Track, val extra: List<TrackAction>)

/** Alles, womit Seiten woandershin führen */
@Stable
class Nav(private val controller: NavHostController, val openPlayer: () -> Unit, private val closePlayer: () -> Unit) {
    var menu by mutableStateOf<TrackMenu?>(null)
        private set

    /** Songs, für die gerade eine Playlist gewählt wird */
    var picking by mutableStateOf<List<Track>?>(null)
        private set

    fun go(route: String) {
        closePlayer()
        controller.navigate(route) { launchSingleTop = true }
    }

    fun back() {
        // Doppeltes Antippen darf nicht die Startseite schließen
        if (controller.previousBackStackEntry != null) controller.popBackStack()
    }

    fun artist(id: String) = go("artist/${Uri.encode(id)}")

    fun collection(kind: String, id: String) = go("$kind/${Uri.encode(id)}")

    fun collection(c: YtCollection) = collection(c.kind, c.id)

    fun showMenu(track: Track, extra: List<TrackAction> = emptyList()) {
        menu = TrackMenu(track, extra)
    }

    fun closeMenu() {
        menu = null
    }

    fun pickPlaylist(tracks: List<Track>) {
        picking = tracks
    }

    fun closePicker() {
        picking = null
    }
}
