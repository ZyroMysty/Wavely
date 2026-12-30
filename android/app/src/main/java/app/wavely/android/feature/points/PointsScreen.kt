package app.wavely.android.feature.points

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.feature.recap.NumberTile
import app.wavely.android.feature.recap.formatDate
import app.wavely.android.feature.recap.formatNumber
import app.wavely.android.feature.recap.localDay
import app.wavely.android.feature.recap.localOffset
import app.wavely.android.feature.recap.plural
import app.wavely.android.feature.recap.weekday
import app.wavely.android.navigation.Nav

internal val Star: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes("M12 17.27L18.18 21l-1.64-7.03L22 9.24l-7.19-.61L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21z"), fill = SolidColor(Color.Black)).build()
}

private const val EXPLAIN = "$NEW_SONG_POINTS Punkte für jeden Song, den du zum ersten Mal hörst"

/** „noch 3 Tage“, am Sonntag „noch bis heute Abend“ */
internal fun timeLeft(now: Long, offset: Long): String {
    val days = 7 - weekday(localDay(now, offset))
    return if (days <= 1) "noch bis heute Abend" else "noch $days Tage"
}

/** Abschnitt auf der Startseite: kurz, der Rest steht auf der eigenen Seite */
internal val homePoints: @Composable (AppGraph, Nav) -> Unit = { graph, nav ->
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val state by PointsFeature.points.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        PointsFeature.points.refresh()
        onPauseOrDispose { }
    }
    val s = state
    if (settings.moduleOn("points") && s != null) {
        Column {
            SectionTitle("Deine Punkte")
            Row(
                Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surface)
                    .clickable { nav.go("points") }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("${formatNumber(s.summary.week)} diese Woche", color = colors.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    val done = s.challenges.count { it.done }
                    Text(
                        if (done == s.challenges.size) "Alle Wochen-Challenges geschafft" else "$done von ${s.challenges.size} Wochen-Challenges geschafft",
                        color = colors.textDim, fontSize = 13.sp,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    s.challenges.forEach { c -> Icon(Star, null, Modifier.size(22.dp), tint = if (c.done) colors.accent else colors.border) }
                }
                Icon(Icons.Chevron, null, Modifier.padding(start = 6.dp), tint = colors.textDim)
            }
        }
    }
}

@Composable
internal fun PointsScreen(graph: AppGraph, nav: Nav) {
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val state by PointsFeature.points.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        PointsFeature.points.refresh()
        onPauseOrDispose { }
    }
    val on = settings.moduleOn("points")
    Column(Modifier.fillMaxSize()) {
        TopBar("Deine Punkte", nav::back)
        val s = state ?: return@Column Loading()
        LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
            if (on) {
                item {
                    Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
                        NumberTile(s.summary.week, "diese Woche", Modifier.weight(1f))
                        NumberTile(s.summary.month, "diesen Monat", Modifier.weight(1f))
                        NumberTile(s.summary.total, "insgesamt", Modifier.weight(1f))
                    }
                }
                item {
                    val hint = if (s.summary.songsTotal == 0) "$EXPLAIN." else "${plural(s.summary.songsWeek.toLong(), "Song", "Songs")} neu entdeckt diese Woche · $EXPLAIN"
                    Text(hint, Modifier.padding(16.dp, 12.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp)
                }
                item { SectionTitle("Wochen-Challenges") }
                item {
                    val now = System.currentTimeMillis()
                    Text(
                        if (s.challenges.all { it.done }) "Alle geschafft! Nächsten Montag gibt es neue." else "Bonuspunkte ${timeLeft(now, localOffset(now))}",
                        Modifier.padding(horizontal = 16.dp), color = colors.textDim, fontSize = 14.sp,
                    )
                }
                items(s.challenges) { Challenge(it) }
                if (s.recent.isNotEmpty()) {
                    item { SectionTitle("Zuletzt") }
                    items(s.recent) { Booking(it) }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
            item {
                fun set(value: Boolean) = graph.settings.update { it.copy(modules = it.modules + ("points" to value)) }
                ListRow(null, "Punkte sammeln", if (on) "Gilt für alle deine Geräte" else "Ausgeschaltet – für neue Songs gibt es gerade keine Punkte", onClick = { set(!on) }) {
                    Switch(on, ::set, Modifier.padding(start = 12.dp))
                }
            }
        }
    }
}

@Composable
private fun Challenge(c: ChallengeStatus) {
    val t = c.template
    Row(Modifier.fillMaxWidth().padding(16.dp, 12.dp).semantics(mergeDescendants = true) { }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(t.title, color = colors.text, fontSize = 15.sp, lineHeight = 20.sp)
            Text(
                when {
                    c.done -> "Geschafft · +${t.bonus} Punkte"
                    t.target == 1 -> "Noch offen · +${t.bonus} Punkte"
                    else -> "${c.count} von ${t.target} · +${t.bonus} Punkte"
                },
                Modifier.padding(top = 2.dp, bottom = 8.dp), color = colors.textDim, fontSize = 13.sp,
            )
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(colors.surface2)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(c.count.toFloat() / t.target).background(colors.accent, CircleShape))
            }
        }
        Spacer(Modifier.width(14.dp))
        Box(Modifier.size(28.dp), Alignment.Center) { if (c.done) Icon(Icons.Check, null, tint = colors.accent) }
    }
}

@Composable
private fun Booking(e: Entry) {
    val now = System.currentTimeMillis()
    val today = localDay(now, localOffset(now))
    val day = when (val d = localDay(e.at, localOffset(e.at))) {
        today -> "heute"
        today - 1 -> "gestern"
        else -> if (today - d < 7) listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag")[weekday(d)] else formatDate(d)
    }
    ListRow(null, e.title.ifEmpty { "Song" }, listOf(if (e.reason == NEW_SONG) e.artist else "Challenge", day).filter { it.isNotEmpty() }.joinToString(" · ")) {
        Text((if (e.amount > 0) "+" else "") + formatNumber(e.amount), Modifier.padding(start = 12.dp), color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}
