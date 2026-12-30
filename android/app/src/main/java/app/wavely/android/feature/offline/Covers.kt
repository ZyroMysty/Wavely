package app.wavely.android.feature.offline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.future

/** Nimmt gespeicherte Cover von Offline-Songs, egal wo in der App sie gezeigt werden */
class OfflineCovers(private val cover: (String) -> File?) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val file = (chain.request.data as? String)?.let(cover) ?: return chain.proceed()
        return chain.withRequest(chain.request.newBuilder().data(file).build()).proceed()
    }
}

/** Cover für Benachrichtigung und Sperrbildschirm über denselben Weg, damit sie auch ohne Internet da sind */
@OptIn(UnstableApi::class)
class CoverBitmaps(private val context: Context, private val scope: CoroutineScope) : BitmapLoader {
    override fun supportsMimeType(mimeType: String) = mimeType.startsWith("image/")

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
        scope.future(Dispatchers.Default) { requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size)) { "Kein Bild" } }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = scope.future(Dispatchers.Default) {
        val request = ImageRequest.Builder(context).data(uri.toString()).size(544).allowHardware(false).build()
        when (val result = SingletonImageLoader.get(context).execute(request)) {
            is SuccessResult -> result.image.toBitmap()
            is ErrorResult -> throw result.throwable
        }
    }
}
