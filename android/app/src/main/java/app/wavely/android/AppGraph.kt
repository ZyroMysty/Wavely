package app.wavely.android

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import app.wavely.android.account.Account
import app.wavely.android.account.AccountException
import app.wavely.android.account.Reports
import app.wavely.android.core.Device
import app.wavely.android.core.ErrorLog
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
import app.wavely.android.youtube.WebSolver
import app.wavely.android.youtube.YtLogin
import app.wavely.android.youtube.YtMusic
import app.wavely.android.youtube.YtPlayer
import app.wavely.android.youtube.YtStreams
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterIsInstance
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
    private val tube = InnerTube(http) { ytLogin.cookies }
    val youtube = YtMusic(tube, ytLogin) { settings.value.hideAiSongs }
    val ytPlayer = YtPlayer(http, tube, ytLogin, WebSolver(app, http, scope))
    val streams = YtStreams(http, ytPlayer) { settings.value.run { if (onMobileData()) streamQualityMobile else streamQuality } }
    val matches = Matches(files, youtube::searchTracks)
    val likes = Likes(youtube, ytLogin, messages, scope)

    val account = Account(files, http)
    val reports = Reports(http, account, BuildConfig.VERSION_NAME, "Android ${Build.VERSION.RELEASE} (${Build.MANUFACTURER} ${Build.MODEL})")

    /** Entwicklungsversionen schreiben nichts in die echte Datenbank */
    val cloudWrites = !BuildConfig.DEBUG

    /** Vor allem, was etwas verschickt oder am Konto ändert; [Firestore] und die Räume passen selbst auf */
    fun checkCloudWrites() {
        if (!cloudWrites) throw AccountException("In der Entwicklungsversion ist das ausgeschaltet.")
    }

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

    /** Mobile Daten oder ein Hotspot mit begrenztem Volumen */
    private fun onMobileData() = app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

    private suspend fun localFile(track: Track): File? =
        track.path?.let(::File)?.takeIf { it.exists() } ?: features.firstNotNullOfOrNull { it.localFile(this, track) }

    /** Eigene Datei, sonst YouTube – andere Dienste über den passenden YouTube-Song */
    suspend fun audioSource(track: Track): AudioSource {
        localFile(track)?.let { return AudioSource.LocalFile(it) }
        val id = matches.videoId(track)
        return AudioSource.Stream { refresh, start -> streams.get(id, refresh, start) }
    }

    fun start() {
        scope.launch { player.events.filterIsInstance<PlayerEvent.Started>().collect { history.add(it.track) } }
        startReports()
        features.forEach { it.start(this) }
        connectFeatures(this)
    }
}

private fun AppGraph.startReports() {
    if (cloudWrites) ErrorLog.send = { report ->
        if (settings.value.errorReports) scope.launch {
            // Nur welcher Song, nicht wie er heißt; eigene Dateien verraten schon mit dem Pfad zu viel
            val song = player.state.value.track?.let { if (it.source == Track.LOCAL) "eigene Datei" else it.key }
            runCatching { reports.error(report.copy(context = report.context ?: song?.let { "Song $it" })) }
        }
    }
    ErrorLog.reportCrash(files.file(""))
}

class WavelyApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        ErrorLog.catchCrashes(File(filesDir, "wavely"), BuildConfig.VERSION_NAME)
        graph = AppGraph(this)
        graph.start()
    }
}

val Context.graph: AppGraph get() = (applicationContext as WavelyApp).graph
