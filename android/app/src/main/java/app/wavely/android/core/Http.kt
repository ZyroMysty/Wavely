package app.wavely.android.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Browser-Kennung für alle Web-Anfragen (YouTube liefert sonst andere Seiten) */
const val WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

/** Hängende Verbindungen abbrechen, damit ein neuer Versuch möglich ist */
fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .build()

class HttpResult(val code: Int, val body: String) {
    val ok get() = code in 200..299
}

/** Anfrage ohne zu blockieren; wird die Coroutine abgebrochen, bricht auch die Anfrage ab */
suspend fun OkHttpClient.fetch(request: Request): HttpResult = suspendCancellableCoroutine { cont ->
    val call = newCall(request)
    cont.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use { HttpResult(it.code, it.body.string()) } }
            if (!cont.isCancelled) result.fold(cont::resume, cont::resumeWithException)
        }
    })
}
