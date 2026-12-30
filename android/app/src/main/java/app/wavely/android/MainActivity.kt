package app.wavely.android

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.wavely.android.core.ui.WavelyTheme
import app.wavely.android.core.ui.isDark
import app.wavely.android.navigation.AppShell
import app.wavely.android.player.PlaybackService
import com.google.common.util.concurrent.ListenableFuture

class MainActivity : ComponentActivity() {
    /** Verbindung zum Dienst, solange die App zu sehen ist: Er übernimmt dann die Benachrichtigung */
    private var connection: ListenableFuture<MediaController>? = null
    private var playerRequests by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) openPlayer(intent)
        setContent {
            val settings by graph.settings.state.collectAsStateWithLifecycle()
            val dark = isDark(settings)
            LaunchedEffect(dark) {
                val clear = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(clear) else SystemBarStyle.light(clear, clear)
                enableEdgeToEdge(style, style)
            }
            WavelyTheme(settings) { AppShell(graph, playerRequests) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openPlayer(intent)
    }

    /** Aus der Benachrichtigung geöffnet: gleich die große Player-Ansicht */
    private fun openPlayer(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_PLAYER, false)) playerRequests++
    }

    override fun onStart() {
        super.onStart()
        connection = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
    }

    override fun onStop() {
        graph.player.saveResume()
        connection?.let(MediaController::releaseFuture)
        connection = null
        super.onStop()
    }

    companion object {
        const val EXTRA_PLAYER = "player"
    }
}
