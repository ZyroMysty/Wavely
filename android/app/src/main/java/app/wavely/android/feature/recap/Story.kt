package app.wavely.android.feature.recap

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import app.wavely.android.AppGraph
import app.wavely.android.core.store.Play
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.sizedImage
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Ersatzfarben, solange kein Cover da ist – dunkel genug für weiße Schrift */
private val PALETTE = listOf(0xFF4A206E, 0xFF18466E, 0xFF761C48, 0xFF105C60, 0xFF783814, 0xFF3A3280, 0xFF226248, 0xFF801E40).map { Color(it) }
private const val SLIDE_MS = 7000f
private const val INTRO_MS = 5000f

/** Alles, was die Folien zeigen */
class StoryData(val stats: Stats, val range: Range, val texts: StoryTexts, val slides: List<Slide>, val discovered: Discovered?, val pointsExtra: String) {
    /** Cover, aus dem die Hintergrundfarbe einer Folie kommt */
    val slideArt: List<String?> = run {
        val songs = stats.topSongs.take(5).mapNotNull { it.play.art }
        fun pick(i: Int) = songs.getOrNull(i % songs.size.coerceAtLeast(1))
        slides.mapIndexed { i, slide ->
            when (slide) {
                Slide.INTRO, Slide.SONG, Slide.END -> stats.topSongs[0].play.art
                Slide.TOP_SONGS -> stats.topSongs[1].play.art ?: pick(0)
                Slide.ARTIST, Slide.TOP_ARTISTS -> stats.topArtists[0].art
                Slide.NEW -> stats.newArtists?.firstOrNull()?.art
                Slide.MOMENT -> stats.moment?.song?.art
                else -> pick(i)
            }
        }
    }

    companion object {
        suspend fun of(plays: List<Play>, range: Range, now: Long, discovered: suspend (Period) -> Discovered?): StoryData? {
            val offset = localOffset(now)
            val period = Period.of(range, now, offset)
            val stats = Stats.compute(plays, period, offset) ?: return null
            val new = discovered(period)?.takeIf { it.songs > 0 }
            val extra = new?.let { StoryTexts.pointsExtra(it.startedAt, period.since, offset) }.orEmpty()
            return StoryData(stats, range, StoryTexts.of(stats, range, now, offset), slidesFor(stats, new?.songs ?: 0), new, extra)
        }
    }
}

/** Rückblick als Story über die ganze Bildschirmfläche: tippen = weiter bzw. zurück, halten = anhalten */
@Composable
fun StoryDialog(graph: AppGraph, plays: List<Play>, range: Range, onClose: () -> Unit) {
    // Einmal berechnen: Während der Story dürfen sich die Folien nicht ändern
    var loaded by remember { mutableStateOf<StoryData?>(null) }
    LaunchedEffect(Unit) {
        loaded = withContext(Dispatchers.Default) { StoryData.of(plays, range, System.currentTimeMillis(), RecapFeature.discovered) }
        if (loaded == null) onClose()
    }
    val data = loaded ?: return
    // Folien sind für Hochformat gebaut
    val activity: Activity? = LocalActivity.current
    DisposableEffect(Unit) {
        val before = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { activity?.requestedOrientation = before }
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { WindowCompat.getInsetsController(it, view).run { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false } }
        }
        Story(graph, data, onClose)
    }
}

@Composable
private fun Story(graph: AppGraph, data: StoryData, onClose: () -> Unit) {
    val context = LocalContext.current
    var index by rememberSaveable { mutableIntStateOf(0) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var held by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(true) }
    var progress by remember { mutableFloatStateOf(0f) }
    val slide = data.slides[index]
    // Mit Vorlesehilfe nicht von selbst weiterblättern
    val reader = remember { context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true }

    val music = remember { mutableStateOf<StoryMusic?>(null) }
    DisposableEffect(Unit) {
        val m = StoryMusic.start(graph, data.stats.topSongs.take(5).map { it.play.toTrack() })
        m?.mute(muted)
        music.value = m
        onDispose { m?.release() }
    }
    LifecycleStartEffect(Unit) {
        visible = true
        music.value?.running(true)
        onStopOrDispose {
            visible = false
            music.value?.running(false)
        }
    }

    fun show(next: Int) {
        val target = next.coerceIn(data.slides.indices)
        progress = 0f
        // Bei den Top-Songs wechselt die Musik zum zweiten Song
        if (target > index && data.slides[target] == Slide.TOP_SONGS) music.value?.song(1)
        index = target
    }

    val running = !held && visible && !reader && slide != Slide.END
    LaunchedEffect(index, running) {
        if (!running) return@LaunchedEffect
        val length = if (slide == Slide.INTRO) INTRO_MS else SLIDE_MS
        // Eigene Uhr statt Animation: Bei abgeschalteten Animationen wären die Folien sonst sofort vorbei
        var last = withFrameMillis { it }
        while (progress < 1f) {
            val now = withFrameMillis { it }
            progress = (progress + (now - last) / length).coerceAtMost(1f)
            last = now
        }
        show(index + 1)
    }

    val found = remember { mutableStateMapOf<Int, Color>() }
    LaunchedEffect(Unit) {
        data.slideArt.withIndex().groupBy({ it.value }, { it.index }).forEach { (url, slides) ->
            val color = url?.let { loadBitmap(context, it, 48) }?.let { b -> coverColor(IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }) }
            if (color != null) slides.forEach { found[it] = Color(color) }
        }
    }
    val background by animateColorAsState(found[index] ?: PALETTE[index % PALETTE.size], tween(600))

    Box(
        Modifier.fillMaxSize().background(background)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        held = true
                        tryAwaitRelease()
                        held = false
                    },
                    onLongPress = { },
                    onTap = { if (it.x < size.width / 3f) show(index - 1) else show(index + 1) },
                )
            }
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Weiter") { show(index + 1); true },
                    CustomAccessibilityAction("Zurück") { show(index - 1); true },
                )
            }
            .safeDrawingPadding(),
    ) {
        AnimatedContent(index, Modifier.fillMaxSize(), transitionSpec = { fadeIn(tween(250)) togetherWith fadeOut(tween(150)) }, label = "Folie") { i ->
            val t = remember { Animatable(0f) }
            LaunchedEffect(Unit) { t.animateTo(1f, tween(1400, easing = LinearOutSlowInEasing)) }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 28.dp, end = 28.dp, top = 72.dp, bottom = 24.dp),
                Arrangement.Center, Alignment.CenterHorizontally,
            ) {
                SlideContent(graph, data, data.slides[i], found[i] ?: PALETTE[i % PALETTE.size], { t.value }) { show(0) }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth().height(3.dp), Arrangement.spacedBy(4.dp)) {
                data.slides.indices.forEach { i ->
                    Box(Modifier.weight(1f).fillMaxHeight().clip(CircleShape).background(Color.White.copy(alpha = 0.3f))) {
                        val part = if (i < index || slide == Slide.END) 1f else if (i == index) progress else 0f
                        Box(Modifier.fillMaxHeight().fillMaxWidth(part).background(Color.White))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                if (music.value != null) {
                    IconButton({
                        muted = !muted
                        music.value?.mute(muted)
                    }) { Icon(if (muted) StoryIcons.Muted else StoryIcons.Sound, if (muted) "Musik an" else "Musik aus", tint = Color.White) }
                }
                IconButton(onClose) { Icon(Icons.Close, "Schließen", tint = Color.White) }
            }
        }
    }
}

/** Kleines Bild zum Auslesen der Farben */
private suspend fun loadBitmap(context: android.content.Context, url: String, px: Int): Bitmap? =
    SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(sizedImage(url, px)).size(px).allowHardware(false).build()).image?.toBitmap()?.let {
        if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it
    }
