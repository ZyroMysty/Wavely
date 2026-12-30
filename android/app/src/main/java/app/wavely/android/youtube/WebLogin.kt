package app.wavely.android.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Browserteil der YouTube-Anmeldung. Das Browserprofil bleibt auch beim Abmelden erhalten: Google
 * erkennt so das Gerät wieder und erneuert die Cookies nur im Browser. Für einen Neuanfang gibt es [reset].
 */
object WebLogin {
    const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F"
    private const val MUSIC_URL = "https://music.youtube.com"

    @SuppressLint("SetJavaScriptEnabled")
    fun WebView.prepareForLogin() {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // Google lehnt Anmeldungen in eingebetteten Browsern an der Kennung ab („wv“)
        settings.userAgentString = settings.userAgentString.replace("; wv", "").replace(Regex("Version/\\S+ "), "")
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    }

    /** Cookies von YouTube Music, sobald dort jemand angemeldet ist */
    fun cookies(): String? = CookieManager.getInstance().getCookie(MUSIC_URL)?.takeIf(YtLogin::hasLogin)

    /** Unsichtbar YouTube Music öffnen und die erneuerten Cookies übernehmen; `null`, wenn dort niemand angemeldet ist */
    suspend fun refresh(context: Context): String? = withContext(Dispatchers.Main) {
        if (cookies() == null) return@withContext null
        val view = WebView(context)
        try {
            view.prepareForLogin()
            val loaded = CompletableDeferred<Boolean>()
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    // Zustimmungs- oder Anmeldeseite: Im Browser ist niemand mehr angemeldet
                    if (url.startsWith("https://consent.") || url.startsWith("https://accounts.google.com")) loaded.complete(false)
                    if (url.startsWith(MUSIC_URL)) loaded.complete(true)
                }
            }
            view.loadUrl("$MUSIC_URL/")
            if (withTimeoutOrNull(30_000) { loaded.await() } != true) return@withContext null
            // Kurz warten, bis die Seite ihre Cookies erneuert hat
            delay(2000)
            CookieManager.getInstance().flush()
            cookies()
        } finally {
            view.destroy()
        }
    }

    /** Gespeicherte Google-Konten im Browserprofil löschen (z. B. für ein anderes Konto) */
    fun reset() {
        CookieManager.getInstance().run {
            removeAllCookies(null)
            flush()
        }
        WebStorage.getInstance().deleteAllData()
    }
}
