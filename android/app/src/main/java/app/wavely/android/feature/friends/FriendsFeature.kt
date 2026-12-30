package app.wavely.android.feature.friends

import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.account.Firestore
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Freunde: was sie gerade hören, Songs und Einladungen schicken, Posteingang, Rangliste.
 *
 * Für andere Funktionen: [service] mit `list` (Freundesliste), `sent` (etwas kam bei einem Freund an),
 * `savePlaylist`, `answerShared` und `send`; Playlist schicken über [pickFriend].
 */
object FriendsFeature : Feature {
    lateinit var service: Friends
        internal set

    /** Womit gerade ein Freund ausgewählt wird */
    internal class Pick(val title: String, val send: (uid: String) -> Unit)

    internal var picking: Pick? = null
        private set

    override val screens = listOf(
        Screen("friends") { graph, nav, _ -> FriendsScreen(graph, nav, service) },
        Screen("friends/send") { _, nav, _ -> PickFriendScreen(nav, service, picking) },
    )

    override val profileEntries = listOf(
        ProfileEntry("Freunde", Icons.Group, "friends") {
            val s by service.state.collectAsStateWithLifecycle()
            when {
                s.inbox.size == 1 -> "1 Nachricht für dich"
                s.inbox.isNotEmpty() -> "${s.inbox.size} Nachrichten für dich"
                s.friends.size == 1 -> "1 Freund"
                s.friends.isNotEmpty() -> "${s.friends.size} Freunde"
                else -> "Songs schicken und zusammen hören"
            }
        },
    )

    override fun start(graph: AppGraph) {
        service = Friends(
            login = graph.account.session,
            db = Firestore(graph.http, CloudToken(graph.account)::get),
            files = graph.files,
            settings = graph.settings,
            messages = graph.messages,
            scope = graph.scope,
            nowPlaying = { graph.player.state.value.let { NowPlaying(it.track, it.playing, graph.player.position.value) } },
            awake = { graph.device.foreground.value || graph.player.state.value.playing },
        )
        service.start()
        graph.scope.launch { graph.device.foreground.collect { if (it) service.wake() } }
        graph.scope.launch {
            graph.player.state.map { it.track?.key to it.playing }.distinctUntilChanged().collect { service.activityChanged() }
        }
    }

    override fun trackActions(graph: AppGraph, track: Track): List<TrackAction> {
        if (service.state.value.friends.isEmpty()) return emptyList()
        return listOf(TrackAction("An Freund schicken", Icons.Group) { nav -> pickFriend(nav, "„${track.title}“ schicken") { service.sendTrack(it, track) } })
    }

    /** Seite „An wen?“ öffnen; [send] bekommt die UID, z. B. für `service.sendPlaylist(uid, name, songs)` */
    fun pickFriend(nav: Nav, title: String, send: (uid: String) -> Unit) {
        picking = Pick(title, send)
        nav.go("friends/send")
    }
}
