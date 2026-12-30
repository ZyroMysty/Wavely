package app.wavely.android.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import app.wavely.android.account.Firestore
import app.wavely.android.account.Session
import app.wavely.android.connectFeatures
import app.wavely.android.core.model.Track
import app.wavely.android.feature.friends.Friends
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.friends.NowPlaying
import app.wavely.android.feature.sharedplaylists.FriendsLink
import app.wavely.android.feature.sharedplaylists.SharedPlaylistsFeature
import app.wavely.android.feature.together.Rtdb
import app.wavely.android.feature.together.TogetherFeature
import app.wavely.android.graph
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Freunde und „Zusammen hören“ ohne Konto ausprobieren, gegen die Firebase-Emulatoren auf dem Rechner:
 * `adb shell am broadcast -n app.wavely.android/.debug.TestServerReceiver --es uid demo --es name Sarah`.
 * Die Token sind unterschriftslos und gelten nur dort.
 */
class TestServerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = context.graph
        if (intent.hasExtra("speed")) return run { graph.player.speedOverride = intent.getStringExtra("speed")?.toFloatOrNull() }
        val uid = intent.getStringExtra("uid") ?: "demo"
        val login = MutableStateFlow<Session?>(Session(uid, "", intent.getStringExtra("name") ?: "Sarah", "", ""))
        val token = suspend { token(uid) }
        val friends = Friends(
            login, Firestore(graph.http, token, "http://10.0.2.2:8189/v1"), graph.files, graph.settings, graph.messages, graph.scope,
            { graph.player.state.value.let { NowPlaying(it.track, it.playing, graph.player.position.value) } },
        )
        FriendsFeature.service = friends
        SharedPlaylistsFeature.friends = FriendsLink(friends, graph.scope)
        friends.start()
        val together = TogetherFeature.create(graph, login, Rtdb(graph.http, token, "http://10.0.2.2:9189", "wavely-cf217"))
        TogetherFeature.service = together
        friends.hostedRoom = { together.hostedCode }
        connectFeatures(graph)
        intent.getStringExtra("play")?.let { ids -> graph.player.playList(ids.split(',').map { Track(Track.YOUTUBE, it, "Song $it", "Test") }) }
        // Gleichlauf messen: genaue Stelle zur Uhrzeit des Rechners
        graph.scope.launch {
            while (true) {
                delay(500)
                val live = graph.player.live
                Log.i("WavelySync", "server=${together.room.value?.clock?.server() ?: SystemClock.elapsedRealtime()} pos=${live.position} playing=${live.playing} loading=${live.loading} speed=${graph.player.speedOverride} song=${graph.player.state.value.track?.id}")
            }
        }
    }

    private fun token(uid: String): String {
        val now = System.currentTimeMillis() / 1000
        fun part(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        return part("""{"alg":"none","typ":"JWT"}""") + "." + part(
            """{"sub":"$uid","user_id":"$uid","aud":"wavely-cf217","iss":"https://securetoken.google.com/wavely-cf217","iat":$now,"auth_time":$now,"exp":${now + 3600},"firebase":{"sign_in_provider":"password"}}""",
        ) + "."
    }
}
