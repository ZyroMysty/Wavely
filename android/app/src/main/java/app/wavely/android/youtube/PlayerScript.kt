package app.wavely.android.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.wavely.android.core.Cause
import app.wavely.android.core.WEB_USER_AGENT
import app.wavely.android.core.WavelyException
import app.wavely.android.core.fetch
import app.wavely.android.core.store.AppJson
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request

/** Verschlüsselte Stream-Adresse: [s] ist die Unterschrift, die erst umgerechnet unter [sp] in die Adresse gehört */
@Serializable
data class LockedUrl(val url: String, val s: String? = null, val sp: String? = null)

/**
 * Player-Skript der YouTube-Webseite. Nur damit lassen sich Adressen entschlüsseln, die YouTube
 * angemeldet ausgibt; am PC macht das yt-dlp mit einer eigenen JavaScript-Umgebung.
 */
class PlayerScript(val timestamp: Int, val code: String) {
    companion object {
        private val VERSION = Regex("""player\\?/([0-9a-f]{8})""")
        private val TIMESTAMP = Regex("""(?:signatureTimestamp|sts):(\d{5})""")

        /** Hier setzt der Player die Adresse eines Formats zusammen: `new g.X(f.url,!0);if(f.s){…}` */
        private val SIGNING = Regex("""([\w$]+)=new (g\.[\w$]+)\(([\w$]+)\.url,!0\);if\(\3\.s\)\{([^{}]*)\}""")
        private const val END = "})(_yt_player)"

        suspend fun load(http: OkHttpClient): PlayerScript {
            suspend fun get(url: String): String {
                val result = http.fetch(Request.Builder().url(url).header("User-Agent", WEB_USER_AGENT).build())
                if (!result.ok) throw InnerTube.httpError(result.code)
                return result.body
            }
            val version = VERSION.find(get("https://www.youtube.com/iframe_api"))?.groupValues?.get(1) ?: throw unreadable("Version")
            return withContext(Dispatchers.Default) { prepare(get("https://www.youtube.com/s/player/$version/player_ias.vflset/en_US/base.js")) }
        }

        /** Hängt `wavelySolve(liste)` an: dieselben Schritte wie der Player, Ergebnis sind die fertigen Adressen */
        fun prepare(script: String): PlayerScript {
            val timestamp = TIMESTAMP.find(script)?.groupValues?.get(1)?.toInt() ?: throw unreadable("Zeitstempel")
            val (url, type, format, sign) = SIGNING.find(script)?.destructured ?: throw unreadable("Unterschrift")
            val end = script.lastIndexOf(END)
            if (end < 0) throw unreadable("Ende")
            val solve = """
                ;window.wavelySolve=function(list){
                function build($format){var $url=new $type($format.url,!0);if($format.s){$sign}return $url}
                function text(u){var p=Object.getPrototypeOf(u);
                for(var k of Object.getOwnPropertyNames(p)){if(k==="constructor"||typeof u[k]!=="function"||u[k].length)continue;
                var t=u[k]();if(typeof t==="string"&&t.indexOf("https://")===0)return t}return null}
                return list.map(function(x){try{return text(build(x))}catch(e){return null}})};
            """.trimIndent()
            return PlayerScript(timestamp, script.substring(0, end) + solve + script.substring(end))
        }

        private fun unreadable(what: String) = WavelyException(Cause.OTHER, "Player-Skript von YouTube nicht lesbar ($what)")
    }
}

/** Rechnet verschlüsselte Adressen um; was nicht geht, ist `null` */
interface UrlSolver {
    /** `signatureTimestamp` des Skripts, muss in der Player-Anfrage stehen */
    suspend fun timestamp(): Int
    suspend fun solve(urls: List<LockedUrl>): List<String?>
}

/**
 * Führt das [PlayerScript] in einem unsichtbaren, vom Netz und vom Browserprofil getrennten Browserfenster aus. Es wird
 * nur bei Bedarf geöffnet und kurz nach der letzten Benutzung geschlossen.
 */
class WebSolver(private val context: Context, private val http: OkHttpClient, private val scope: CoroutineScope) : UrlSolver {
    private val lock = Mutex()
    private var script: PlayerScript? = null
    private var loadedAt = 0L
    private var view: WebView? = null
    private var closing: Job? = null

    override suspend fun timestamp() = lock.withLock { script().timestamp }

    private suspend fun script(): PlayerScript {
        script?.takeIf { SystemClock.elapsedRealtime() - loadedAt < MAX_AGE }?.let { return it }
        return PlayerScript.load(http).also {
            script = it
            loadedAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) { close() }
        }
    }

    override suspend fun solve(urls: List<LockedUrl>): List<String?> = lock.withLock {
        val code = script().code
        withContext(Dispatchers.Main) {
            closing?.cancel()
            try {
                val result = CompletableDeferred<String>()
                (view ?: open(code)).evaluateJavascript("wavelySolve(${AppJson.encodeToString(urls)})") { result.complete(it) }
                val json = withTimeoutOrNull(10_000) { result.await() }
                runCatching { AppJson.decodeFromString<List<String?>>(json!!) }.getOrElse {
                    close()
                    throw WavelyException(Cause.OTHER, "Player-Skript von YouTube lief nicht", it)
                }
            } finally {
                closing = scope.launch {
                    delay(KEEP_MS)
                    lock.withLock { close() }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun open(code: String): WebView {
        val view = WebView(context).also { this.view = it }
        view.settings.javaScriptEnabled = true
        val loaded = CompletableDeferred<Unit>()
        view.webViewClient = object : WebViewClient() {
            /** Nur das Skript; alles andere bleibt leer, das Fenster kommt nicht ins Netz */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val body = if (request.url.path == "/player.js") code else ""
                return WebResourceResponse("text/javascript", "utf-8", ByteArrayInputStream(body.toByteArray()))
            }

            override fun onPageFinished(view: WebView, url: String) {
                loaded.complete(Unit)
            }
        }
        view.loadDataWithBaseURL("$HOST/", "<!DOCTYPE html><script src=\"$HOST/player.js\"></script>", "text/html", "utf-8", null)
        if (withTimeoutOrNull(20_000) { loaded.await() } == null) {
            close()
            throw WavelyException(Cause.OTHER, "Player-Skript von YouTube lädt nicht")
        }
        return view
    }

    private fun close() {
        view?.destroy()
        view = null
    }

    private companion object {
        const val HOST = "https://wavely.invalid"
        const val KEEP_MS = 60_000L
        const val MAX_AGE = 6 * 60 * 60 * 1000L
    }
}
