package app.wavely.android.core.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wavely.android.core.model.Track
import coil3.compose.AsyncImage

private val SIZE = Regex("=w\\d+-h\\d+")
private val SQUARE = Regex("=s\\d+")

/** Bildadresse in passender Größe (Google liefert jede gewünschte) */
fun sizedImage(url: String?, px: Int): String? = when {
    url == null -> null
    "googleusercontent.com" !in url && "ggpht.com" !in url -> url
    SIZE.containsMatchIn(url) -> url.replace(SIZE, "=w$px-h$px")
    else -> url.replace(SQUARE, "=s$px")
}

fun Track.coverUrl(px: Int): String? = sizedImage(artworkUrl, px)

/** 188.0 → „3:08“ */
fun formatTime(seconds: Double): String {
    val s = seconds.toLong().coerceAtLeast(0)
    val rest = "%02d".format(s % 60)
    return if (s >= 3600) "${s / 3600}:${"%02d".format(s / 60 % 60)}:$rest" else "${s / 60}:$rest"
}

/** Bild mit Ersatzsymbol; [px]: gewünschte Auflösung */
@Composable
fun Cover(url: String?, modifier: Modifier = Modifier, px: Int = 226, shape: Shape = RoundedCornerShape(8.dp), icon: ImageVector = Icons.Music) {
    Box(modifier.clip(shape).background(colors.surface2), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.fillMaxSize(0.4f), tint = colors.border)
        if (url != null) AsyncImage(sizedImage(url, px), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

/** Kopfzeile mit Zurück-Pfeil für Unterseiten */
@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 56.dp).padding(start = if (onBack == null) 16.dp else 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconButton(onBack) { Icon(Icons.Back, "Zurück", tint = colors.text) }
        Text(
            title, Modifier.weight(1f).semantics { heading() },
            color = colors.text, fontSize = if (onBack == null) 26.sp else 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 20.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).semantics { heading() }, color = colors.text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        if (action != null) TextButton(onAction) { Text(action, color = colors.accent) }
    }
}

/** Songzeile. Antippen spielt, lange drücken oder ⋮ öffnet das Menü. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(
    track: Track,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    playing: Boolean = false,
    /** Nummer statt Cover (Albumseite) */
    number: Int? = null,
    /** Abstand zum linken Rand */
    inset: Dp = 16.dp,
    /** Zusatz hinter Künstler und Länge, z. B. wer den Song hinzugefügt hat */
    note: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onMenu, onLongClickLabel = "Menü")
            .padding(start = inset, top = 6.dp, bottom = 6.dp, end = 4.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (number != null) {
            Text("$number", Modifier.width(28.dp), color = if (playing) colors.accent else colors.textDim, fontSize = 14.sp, textAlign = TextAlign.Center)
        } else {
            Cover(track.artworkUrl, Modifier.size(48.dp), px = 160)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, color = if (playing) colors.accent else colors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = listOfNotNull(track.artist, track.duration.takeIf { it > 0 }?.let(::formatTime), note).joinToString(" · ")
            if (line.isNotEmpty()) Text(line, color = colors.textDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
        IconButton(onMenu) { Icon(Icons.More, "Menü zu ${track.title}", tint = colors.textDim) }
    }
}

/** Kachel für Album, Playlist, Song oder Künstler (rund) */
@Composable
fun Tile(title: String, subtitle: String?, image: String?, onClick: () -> Unit, modifier: Modifier = Modifier, round: Boolean = false, icon: ImageVector = Icons.Album) {
    Column(
        modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(6.dp),
        horizontalAlignment = if (round) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Cover(image, Modifier.fillMaxWidth().aspectRatio(1f), px = 400, shape = if (round) CircleShape else RoundedCornerShape(10.dp), icon = icon)
        Spacer(Modifier.height(8.dp))
        Text(title, color = colors.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!subtitle.isNullOrEmpty()) Text(subtitle, color = colors.textDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Waagerechte Reihe von Kacheln */
@Composable
fun <T> TileRow(items: List<T>, width: Dp = 148.dp, tile: @Composable (T, Modifier) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        items(items) { tile(it, Modifier.width(width)) }
    }
}

@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = colors.accent) }
}

/** Leerer Zustand oder Fehler: Symbol, Satz und höchstens ein Knopf */
@Composable
fun Notice(icon: ImageVector, title: String, text: String?, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Column(modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(colors.surface2), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(28.dp), tint = colors.textDim)
        }
        Spacer(Modifier.height(16.dp))
        Text(title, color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (text != null) {
            Spacer(Modifier.height(6.dp))
            Text(text, color = colors.textDim, fontSize = 14.sp, textAlign = TextAlign.Center, lineHeight = 20.sp)
        }
        if (action != null) {
            Spacer(Modifier.height(18.dp))
            PrimaryButton(action, onAction)
        }
    }
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    Button(onClick, modifier.heightIn(min = 46.dp), enabled = enabled) { ButtonContent(text, icon) }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null) {
    OutlinedButton(onClick, modifier.heightIn(min = 46.dp)) { ButtonContent(text, icon, colors.text) }
}

@Composable
private fun ButtonContent(text: String, icon: ImageVector?, color: Color = Color.Unspecified) {
    if (icon != null) {
        Icon(icon, null, Modifier.size(20.dp), tint = if (color == Color.Unspecified) colors.onAccent else color)
        Spacer(Modifier.width(8.dp))
    }
    Text(text, color = color, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

/** Zeile in Profil, Einstellungen und Menüs */
@Composable
fun ListRow(
    icon: ImageVector?,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    tint: Color = colors.text,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(24.dp), tint = if (tint == colors.text) colors.textDim else tint)
            Spacer(Modifier.width(18.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = tint, fontSize = 15.sp)
            if (!subtitle.isNullOrEmpty()) Text(subtitle, color = colors.textDim, fontSize = 13.sp, lineHeight = 18.sp)
        }
        trailing()
    }
}

/** Zeile mit Schalter */
@Composable
fun Toggle(title: String, text: String, on: Boolean, set: (Boolean) -> Unit) =
    ListRow(null, title, text, onClick = { set(!on) }) { Switch(on, set, Modifier.padding(start = 12.dp)) }
