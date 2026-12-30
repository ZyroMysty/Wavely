package app.wavely.android.feature.together

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.TrackAction
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.feature.friends.CloudToken
import app.wavely.android.feature.friends.FriendsFeature
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Zusammen hören: Räume mit Code, Handy und PC gemischt.
 *
 * Für andere Funktionen: `service.withOthers()` (gerade mit mindestens einer weiteren Person im Raum),
 * `service.room` und [invite].
 */
object TogetherFeature : Feature {
    lateinit var service: Together
        internal set

    override val screens = listOf(Screen("together") { graph, nav, _ -> TogetherScreen(graph, nav, service) })

    override val profileEntries = listOf(
        ProfileEntry("Zusammen hören", Icons.Headphones, "together") {
            val room by service.room.collectAsStateWithLifecycle()
            room?.let { r -> if (r.hosting) "Dein Raum ist offen · Code ${r.code}" else "Du bist bei ${r.hostName} dabei" } ?: "Gleichzeitig dasselbe hören"
        },
    )

    override val homeSection = @androidx.compose.runtime.Composable { _: AppGraph, nav: app.wavely.android.navigation.Nav -> RoomBanner(service) { nav.go("together") } }

    override fun start(graph: AppGraph) {
        service = create(graph, graph.account.session, Rtdb(graph.http, CloudToken(graph.account)::get))
        service.start()
        FriendsFeature.service.hostedRoom = { service.hostedCode }
    }

    internal fun create(graph: AppGraph, login: kotlinx.coroutines.flow.StateFlow<app.wavely.android.account.Session?>, db: Rtdb): Together {
        val awake = (graph.app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wavely:together").apply { setReferenceCounted(false) }
        return Together(
            login, db, ControllerPlayer(graph.player), graph.files, graph.messages, graph.scope,
            now = SystemClock::elapsedRealtime,
            // Zwischen zwei Songs ist kurz Stille: Das Handy darf dann nicht einschlafen
            keepAwake = { on -> if (on) awake.acquire(90_000) else if (awake.isHeld) awake.release() },
            roomChanged = { FriendsFeature.service.activityChanged() },
        )
    }

    fun enabled(graph: AppGraph) = graph.settings.value.modules["together"] != false

    override fun trackActions(graph: AppGraph, track: Track): List<TrackAction> {
        if (!enabled(graph) || graph.player.state.value.track?.sameAs(track) != true) return emptyList()
        return listOf(TrackAction(if (service.room.value == null) "Zusammen hören" else "Zusammen hören (aktiv)", Icons.Headphones) { nav -> nav.go("together") })
    }

    /** Freund in den eigenen Raum einladen, bei Bedarf wird einer geöffnet */
    fun invite(uid: String) {
        val friends = FriendsFeature.service
        service.invite({ friends.checkAllowed(uid, "invite") }) { me, code ->
            friends.send(me, uid, "invite", buildJsonObject { put("room", code) })
            "Einladung an ${friends.state.value.nameOf(uid)} geschickt"
        }
    }
}
