package app.wavely.android.feature.recap

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.sizedImage
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val dim = Color.White.copy(alpha = 0.75f)

internal object StoryIcons {
    val Sound by icon("M3 9v6h4l5 5V4L7 9H3zm13.5 3c0-1.77-1.02-3.29-2.5-4.03v8.05c1.48-.73 2.5-2.25 2.5-4.02z")
    val Muted by icon("M7 9v6h4l5 5V4l-5 5H7z M3.3 2.3L2 3.6 20.4 22l1.3-1.3z")

    private fun icon(path: String) = lazy(LazyThreadSafetyMode.NONE) {
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(addPathNodes(path), fill = SolidColor(Color.Black)).build()
    }
}

/** Inhalt einer Folie; [time] läuft beim Erscheinen von 0 bis 1 */
@Composable
internal fun SlideContent(graph: AppGraph, data: StoryData, slide: Slide, color: Color, time: () -> Float, replay: () -> Unit) {
    val s = data.stats
    val t = data.texts
    val x = time()
    // Kommt nacheinander: erst das Wichtige, dann die Ergänzungen
    val late = (x * 2 - 1).coerceIn(0f, 1f)
    fun count(n: Long) = formatNumber((n * x.toDouble()).roundToLong())
    when (slide) {
        Slide.INTRO -> {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                s.topSongs.take(4).forEachIndexed { i, song ->
                    val a = (x * 2.2f - i * 0.25f).coerceIn(0f, 1f)
                    StoryCover(song.play.art, 66.dp, Modifier.offset(y = 80.dp * (1 - a) * (if (i % 2 == 0) 1 else -1)).alpha(a))
                }
            }
            Spacer(Modifier.height(36.dp))
            Big("Dein Sound", 52.sp)
            Sub(t.intro, late, 19.sp)
        }
        Slide.TIME -> {
            Kicker("DU HAST")
            Big(count(s.minutes), 80.sp)
            Kicker(if (s.minutes == 1L) "MINUTE MUSIK GEHÖRT" else "MINUTEN MUSIK GEHÖRT")
            Spacer(Modifier.height(20.dp))
            Sub(t.hours, late)
            if (t.compare.isNotEmpty()) Pill((if (t.compareSign > 0) "▲ " else if (t.compareSign < 0) "▼ " else "") + t.compare, late)
            Sub(t.days, late, 15.sp)
        }
        Slide.SONG -> {
            Kicker("DEIN SONG")
            val song = s.topSongs[0]
            StoryCover(song.play.art, 236.dp, Modifier.padding(vertical = 20.dp).offset(y = 100.dp * (1 - x)).alpha(x))
            Big(song.play.title, 30.sp, x)
            Sub(song.play.artist, x)
            Spacer(Modifier.height(14.dp))
            Big(t.songValue, 40.sp, late)
            Sub(t.songExtra, late)
        }
        Slide.TOP_SONGS -> Ranking("DEINE TOP-SONGS", "Rauf und runter", x, s.topSongs.take(5).map { Entry(it.play.title, it.play.artist, "${formatNumber(it.plays.toLong())}×", it.play.art) }, false)
        Slide.ARTIST -> {
            Kicker("DEIN KÜNSTLER")
            val artist = s.topArtists[0]
            StoryCover(artist.art, 220.dp, Modifier.padding(vertical = 20.dp).offset(x = (-120).dp * (1 - x)).alpha(x), round = true)
            Big(artist.name, 38.sp, x)
            Big(t.artistValue, 28.sp, late)
            Sub(t.artistExtra, late)
        }
        Slide.TOP_ARTISTS -> Ranking("DEINE TOP-KÜNSTLER", "Immer dabei", x, s.topArtists.take(5).map { Entry(it.name, plural(it.songs.toLong(), "Song", "Songs"), "${formatNumber(it.seconds / 60)} Min.", it.art) }, true)
        Slide.NEW -> {
            val new = s.newArtists.orEmpty()
            Kicker("NEU ENTDECKT")
            Big(count(new.size.toLong()), 80.sp)
            Sub("Künstler hast du zum ersten Mal gehört", x)
            Row(Modifier.padding(top = 28.dp), Arrangement.spacedBy(14.dp)) {
                new.take(3).forEach { a ->
                    Column(Modifier.width(92.dp).alpha(late), horizontalAlignment = Alignment.CenterHorizontally) {
                        StoryCover(a.art, 88.dp, round = true)
                        Text(a.name, Modifier.padding(top = 8.dp), Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Slide.POINTS -> data.discovered?.let { d ->
            Kicker("DU HAST")
            Big(count(d.songs.toLong()), 80.sp)
            Kicker(if (d.songs == 1) "NEUEN SONG ENTDECKT" else "NEUE SONGS ENTDECKT")
            Pill("+${formatNumber(d.points)} Punkte", late)
            Sub("Für jeden Song, den du zum ersten Mal hörst", late, 16.sp)
            Sub(data.pointsExtra, late, 14.sp)
        }
        Slide.TYPE -> {
            Kicker("DEIN HÖRTYP")
            Big(s.listenerType.title, 42.sp, x)
            Sub(s.listenerType.text, x)
            Hours(s, x)
            Sub(t.typeExtra, late, 16.sp)
        }
        Slide.MOMENT -> s.moment?.let { m ->
            Kicker(if (m is Moment.Earworm) "DEIN OHRWURM" else "DEIN COMEBACK")
            StoryCover(m.song.art, 220.dp, Modifier.padding(vertical = 20.dp).graphicsLayer { rotationZ = (1 - x) * -20; alpha = x })
            Big(m.song.title, 30.sp, x)
            Sub(m.song.artist, x)
            Sub(t.moment, late, 19.sp, FontWeight.Bold)
        }
        Slide.SOURCES -> {
            Kicker("DEINE QUELLEN")
            Big("Woher deine Musik kommt", 30.sp)
            Spacer(Modifier.height(20.dp))
            s.sources.forEach { (src, seconds) ->
                Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(vertical = 10.dp)) {
                    Row {
                        Text(sourceName(src), Modifier.weight(1f), Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("${percent(seconds, s.seconds)} · ${formatNumber(seconds / 60)} Min.", color = dim, fontSize = 15.sp)
                    }
                    Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(8.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.2f))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(seconds.toFloat() / s.seconds.coerceAtLeast(1) * x).clip(CircleShape).background(Color.White))
                    }
                }
            }
        }
        Slide.END -> End(graph, data, color, replay)
    }
}

@Composable
private fun Kicker(text: String) = Text(text, color = dim, fontSize = 15.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, textAlign = TextAlign.Center)

@Composable
private fun Big(text: String, size: TextUnit, alpha: Float = 1f) = Text(
    text, Modifier.fillMaxWidth().alpha(alpha), Color.White, fontSize = size, fontWeight = FontWeight.ExtraBold, lineHeight = size * 1.15f,
    textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun Sub(text: String, alpha: Float = 1f, size: TextUnit = 17.sp, weight: FontWeight = FontWeight.Normal) {
    if (text.isNotEmpty()) Text(text, Modifier.padding(top = 8.dp).alpha(alpha), Color.White.copy(alpha = 0.9f), fontSize = size, fontWeight = weight, lineHeight = size * 1.35f, textAlign = TextAlign.Center)
}

@Composable
private fun Pill(text: String, alpha: Float) = Text(
    text, Modifier.padding(vertical = 16.dp).alpha(alpha).background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(22.dp)).padding(18.dp, 10.dp),
    Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
)

/** Ohne Hardware-Bitmap, sonst lässt sich das Abschlussbild auf älteren Geräten nicht speichern */
@Composable
private fun StoryCover(url: String?, size: Dp, modifier: Modifier = Modifier, round: Boolean = false) {
    Box(modifier.size(size).clip(if (round) CircleShape else RoundedCornerShape(size * 0.06f)).background(Color.White.copy(alpha = 0.14f)), Alignment.Center) {
        Icon(if (round) Icons.Person else Icons.Music, null, Modifier.fillMaxSize(0.4f), tint = Color.White.copy(alpha = 0.5f))
        if (url != null) {
            val px = if (size > 100.dp) 544 else 226
            AsyncImage(ImageRequest.Builder(LocalContext.current).data(sizedImage(url, px)).allowHardware(false).build(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

private class Entry(val title: String, val subtitle: String, val value: String, val art: String?)

@Composable
private fun Ranking(kicker: String, title: String, x: Float, list: List<Entry>, round: Boolean) {
    Kicker(kicker)
    Big(title, 34.sp)
    Spacer(Modifier.height(20.dp))
    list.forEachIndexed { i, e ->
        // Von hinten nach vorne, Platz 1 zuletzt
        val a = (x * 3 - (list.size - 1 - i) * 0.4f).coerceIn(0f, 1f)
        Row(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(vertical = 7.dp).offset(x = 60.dp * (1 - a)).alpha(a), verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}", Modifier.width(28.dp), Color.White, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
            StoryCover(e.art, 54.dp, round = round)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(e.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (e.subtitle.isNotEmpty()) Text(e.subtitle, color = dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(e.value, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun Hours(s: Stats, x: Float) {
    val max = s.hours.max().coerceAtLeast(1)
    Column(Modifier.padding(vertical = 26.dp).widthIn(max = 420.dp)) {
        Row(Modifier.fillMaxWidth().height(110.dp), Arrangement.spacedBy(2.dp), Alignment.Bottom) {
            s.hours.forEachIndexed { h, v ->
                Box(
                    Modifier.weight(1f).fillMaxHeight(v.toFloat() / max * x).heightIn(min = 2.dp)
                        .background(Color.White.copy(alpha = if (h == s.peakHour) 1f else 0.4f), RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            listOf(0, 6, 12, 18).forEach { Text("$it Uhr", Modifier.weight(1f), dim, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun End(graph: AppGraph, data: StoryData, color: Color, replay: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val layer = rememberGraphicsLayer()
    var saved by rememberSaveable { mutableStateOf(false) }

    fun withImage(use: suspend (Bitmap) -> Unit) {
        scope.launch {
            try {
                use(layer.toImageBitmap().asAndroidBitmap())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Wavely", "Abschlussbild", e)
                Toast.makeText(context, "Das Bild konnte nicht erstellt werden.", Toast.LENGTH_LONG).show()
            }
        }
    }

    Box(Modifier.widthIn(max = 380.dp).drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }) { Card(data, color) }
    Spacer(Modifier.height(18.dp))
    StoryButton("Teilen", Icons.Share) { withImage { share(context, it) } }
    // Vor Android 10 bräuchte das eine Berechtigung; dort geht es über „Teilen“
    if (Build.VERSION.SDK_INT >= 29) StoryButton("Bild speichern", Icons.Download) {
        withImage {
            withContext(Dispatchers.IO) { save(context, it, data.texts.playlistName) }
            Toast.makeText(context, "Bild gespeichert – du findest es in deinen Fotos", Toast.LENGTH_SHORT).show()
        }
    }
    RecapFeature.savePlaylist?.let { savePlaylist ->
        StoryButton(if (saved) "Playlist gespeichert" else "Top-Songs als Playlist speichern", if (saved) Icons.Check else Icons.PlaylistAdd) {
            if (!saved) savePlaylist(data.texts.playlistName, data.stats.topSongs.take(20).map { it.play.toTrack() })
            saved = true
        }
    }
    StoryButton("Nochmal ansehen", Icons.Refresh, replay)
}

/** Das Bild zum Teilen */
@Composable
private fun Card(data: StoryData, color: Color) {
    val s = data.stats
    Column(Modifier.fillMaxWidth().background(color).background(Color.White.copy(alpha = 0.1f)).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Dein Sound", Modifier.weight(1f), Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
            Text(data.texts.rangeShort, color = dim, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        Row(Modifier.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            StoryCover(s.topSongs[0].play.art, 124.dp)
            Column(Modifier.padding(start = 16.dp)) {
                Text("Minuten gehört", color = dim, fontSize = 13.sp)
                Text(formatNumber(s.minutes), color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                Text("Hörtyp", Modifier.padding(top = 4.dp), dim, fontSize = 13.sp)
                Text(s.listenerType.title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            CardList("Top-Künstler", s.topArtists.take(5).map { it.name }, Modifier.weight(1f))
            CardList("Top-Songs", s.topSongs.take(5).map { it.play.title }, Modifier.weight(1f))
        }
        Text("Erstellt mit Wavely", Modifier.padding(top = 14.dp), Color.White.copy(alpha = 0.6f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CardList(title: String, items: List<String>, modifier: Modifier) = Column(modifier) {
    Text(title, Modifier.padding(bottom = 4.dp), dim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    items.forEachIndexed { i, text ->
        Row(Modifier.padding(vertical = 2.dp)) {
            Text("${i + 1}", Modifier.width(16.dp), Color.White, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
            Text(text, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StoryButton(text: String, icon: ImageVector, onClick: () -> Unit) = FilledTonalButton(
    onClick, Modifier.widthIn(max = 380.dp).fillMaxWidth().heightIn(min = 46.dp),
    colors = ButtonDefaults.filledTonalButtonColors(containerColor = Color.White.copy(alpha = 0.16f), contentColor = Color.White),
) {
    Icon(icon, null, Modifier.size(20.dp))
    Spacer(Modifier.width(8.dp))
    Text(text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private suspend fun share(context: Context, image: Bitmap) {
    val file = File(context.cacheDir, "share/dein-sound.png")
    withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // Für die Vorschau im Auswahlfenster
    send.clipData = android.content.ClipData.newRawUri(null, uri)
    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

private fun save(context: Context, image: Bitmap, name: String) {
    if (Build.VERSION.SDK_INT < 29) return
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name.replace(Regex("[:/\\\\?*\"<>|]"), "-") + ".png")
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Wavely")
    }
    val resolver = context.contentResolver
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(resolver.openOutputStream(uri)).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } catch (e: Exception) {
        resolver.delete(uri, null, null)
        throw e
    }
}
