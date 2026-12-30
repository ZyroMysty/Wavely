package app.wavely.android.youtube

import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayerEvent
import app.wavely.android.youtube.WebLogin.prepareForLogin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch

/** Anmeldung bei YouTube Music */
object YouTubeFeature : Feature {
    /** Echte YouTube-Songs auch im Verlauf von YouTube Music eintragen */
    override fun start(graph: AppGraph) {
        graph.scope.launch {
            graph.player.events.filterIsInstance<PlayerEvent.Started>().collect { (track) ->
                if (track.source != Track.YOUTUBE || !graph.ytPlayer.loggedIn || !graph.settings.value.syncYouTubeHistory) return@collect
                launch {
                    try {
                        graph.ytPlayer.reportPlay(track.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("Wavely", "YouTube-Verlauf", e)
                    }
                }
            }
        }
    }

    override val screens = listOf(
        Screen("youtube") { graph, nav, _ -> YouTubeAccountScreen(graph, nav) },
        Screen("youtube/login") { graph, nav, _ -> YouTubeLoginScreen(graph, nav) },
    )
    override val profileEntries = listOf(
        ProfileEntry("YouTube Music", Icons.YouTube, "youtube") { graph ->
            when (graph.ytLogin.state.collectAsStateWithLifecycle().value) {
                YtLoginState.LOGGED_IN -> "Angemeldet"
                YtLoginState.EXPIRED -> "Anmeldung abgelaufen"
                YtLoginState.LOGGED_OUT -> "Nicht angemeldet"
            }
        },
    )
}

@Composable
private fun YouTubeAccountScreen(graph: AppGraph, nav: Nav) {
    val state by graph.ytLogin.state.collectAsStateWithLifecycle()
    var account by remember { mutableStateOf<YtAccount?>(null) }
    LaunchedEffect(state) {
        account = null
        if (state != YtLoginState.LOGGED_IN) return@LaunchedEffect
        try {
            account = graph.youtube.account()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ohne Namen geht es auch
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("YouTube Music", nav::back)
        if (state == YtLoginState.LOGGED_IN) {
            ListRow(Icons.YouTube, account?.name ?: "Angemeldet", account?.handle)
            ListRow(Icons.Logout, "Abmelden", "Deine Bibliothek bei YouTube bleibt, wie sie ist", onClick = {
                graph.ytLogin.logout()
                graph.messages.show("Von YouTube Music abgemeldet")
            })
        } else {
            ListRow(
                Icons.YouTube,
                if (state == YtLoginState.EXPIRED) "Anmeldung abgelaufen" else "Nicht angemeldet",
                "Suchen und Hören geht auch ohne. Mit Anmeldung kommen deine Playlists, Alben und Lieblingssongs dazu.",
            )
            ListRow(null, "Anmelden", tint = colors.accent, onClick = { nav.go("youtube/login") })
        }
        ListRow(Icons.Refresh, "Anmeldefenster zurücksetzen", "Vergisst das gespeicherte Google-Konto, z. B. um ein anderes zu nehmen", onClick = {
            WebLogin.reset()
            graph.messages.show("Anmeldefenster zurückgesetzt")
        })
    }
}

/** Googles Anmeldeseite; sobald YouTube Music die Anmelde-Cookies hat, werden sie übernommen */
@Composable
private fun YouTubeLoginScreen(graph: AppGraph, nav: Nav) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }

    fun check() {
        val cookie = WebLogin.cookies()
        if (checking || cookie == null) return // Noch nicht angemeldet
        checking = true
        scope.launch {
            try {
                graph.ytLogin.accept(cookie)
                CookieManager.getInstance().flush()
                graph.messages.show("Bei YouTube Music angemeldet")
                nav.back()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checking = false
                graph.messages.problem("Die Anmeldung hat nicht geklappt", e, "Nochmal") { web?.loadUrl(WebLogin.LOGIN_URL) }
            }
        }
    }

    BackHandler(web?.canGoBack() == true && !checking) { web?.goBack() }
    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar("Bei YouTube Music anmelden", nav::back)
        if (checking) return@Column Loading()
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = colors.accent)
        AndroidView(
            factory = { context ->
                WebView(context).apply {
                    prepareForLogin()
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                            loading = true
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            loading = false
                            if (url.startsWith("https://music.youtube.com")) check()
                        }
                    }
                    loadUrl(WebLogin.LOGIN_URL)
                    web = this
                }
            },
            modifier = Modifier.weight(1f),
            onRelease = {
                web = null
                it.destroy()
            },
        )
    }
}
