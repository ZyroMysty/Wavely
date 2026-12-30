package app.wavely.android

import android.app.Application
import android.content.Context
import app.wavely.android.account.Account
import app.wavely.android.core.Device
import app.wavely.android.core.Messages
import app.wavely.android.core.model.Track
import app.wavely.android.core.newHttpClient
import app.wavely.android.core.store.History
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.PlayLog
import app.wavely.android.core.store.SettingsStore
import app.wavely.android.player.AudioSource
import app.wavely.android.player.PlayerController
import app.wavely.android.player.PlayerEvent
import app.wavely.android.player.PlayerSources
import app.wavely.android.player.SmartShuffle
import app.wavely.android.youtube.InnerTube
import app.wavely.android.youtube.Likes
import app.wavely.android.youtube.Matches
import app.wavely.android.youtube.WebLogin
import app.wavely.android.youtube.YtLogin
import app.wavely.android.youtube.YtMusic
import app.wavely.android.youtube.YtStreams
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Alle gemeinsamen Bausteine der App, einmal je Prozess. Funktionen bekommen den Graph übergeben
 * und halten eigene Zustände in ihrem Paket.
 */
class AppGraph(val app: Application) {
    /** Läuft so lange wie die App, im UI-Thread */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val http = newHttpClient()
    val files = JsonFiles(File(app.filesDir, "wavely"))
    val settings = SettingsStore(files)
    val messages = Messages()
    val device = Device(app)
    val history = History(files, scope, Dispatchers.IO)
    val plays = PlayLog(files)

    val ytLogin = YtLogin(files, http) { WebLogin.refresh(app) }
    val youtube = YtMusic(InnerTube(http) { ytLogin.cookies }, ytLogin)
    val streams = YtStreams(http) { settings.value.streamQuality }
    val matches = Matches(files, youtube::searchTracks)
    val likes = Likes(youtube, ytLogin, messages, scope)

    val account = Account(files, http)

    val player: PlayerController by lazy {
        PlayerController(
            app, http, scope, files, settings, messages,
            PlayerSources(
                audio = ::audioSource,
                prefetch = { track -> if (localFile(track) == null) runCatching { matches.videoId(track) }.getOrNull()?.let { streams.prefetch(it) } },
                radio = { track -> youtube.radio(matches.videoId(track)) },
                shuffle = {
                    SmartShuffle(
                        recent = history.entries.value.take(SmartShuffle.RECENT_COUNT).withIndex().reversed().associate { (ago, e) -> e.track.key to ago },
                        liked = likes.ids.value.mapTo(HashSet()) { "${Track.YOUTUBE}:$it" },
                    )
                },
            ),
        )
    }

    private suspend fun localFile(track: Track): File? =
        track.path?.let(::File)?.takeIf { it.exists() } ?: features.firstNotNullOfOrNull { it.localFile(this, track) }

    /** Eigene Datei, sonst YouTube – andere Dienste über den passenden YouTube-Song */
    suspend fun audioSource(track: Track): AudioSource {
        localFile(track)?.let { return AudioSource.LocalFile(it) }
        val id = matches.videoId(track)
        return AudioSource.Stream { refresh -> streams.get(id, refresh) }
    }

    fun start() {
        scope.launch { player.events.filterIsInstance<PlayerEvent.Started>().collect { history.add(it.track) } }
        scope.launch { settings.state.map { it.streamQuality }.distinctUntilChanged().drop(1).collect { streams.clear() } }
        features.forEach { it.start(this) }
    }
}

class WavelyApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.start()
    }
}

val Context.graph: AppGraph get() = (applicationContext as WavelyApp).graph
