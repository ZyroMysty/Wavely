package app.wavely.android.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.store.Settings
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Toggle
import app.wavely.android.core.ui.colors

/** Was auf der Startseite steht: in den Einstellungen und unter „Anpassen“ */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeOptions(graph: AppGraph) {
    val s by graph.settings.state.collectAsStateWithLifecycle()
    fun set(change: (Settings) -> Settings) = graph.settings.update(change)
    SectionTitle("Startseite")
    Text("Stimmungen", Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), color = colors.text, fontSize = 15.sp)
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Mood.entries.forEach { m ->
            val on = m.id in s.homeMoods
            FilterChip(on, { set { it.copy(homeMoods = if (on) it.homeMoods - m.id else it.homeMoods + m.id) } }, { Text(m.label) })
        }
    }
    Toggle("Weiterhören", "Zuletzt gehörte Listen und Songs", s.homeContinue) { v -> set { it.copy(homeContinue = v) } }
    Toggle("Tagesmixe", "Jeden Tag neu aus deinen Künstlern gemischt", s.homeMixes) { v -> set { it.copy(homeMixes = v) } }
    Toggle("Neu von deinen Künstlern", "Alben und Singles der letzten vier Wochen", s.homeReleases) { v -> set { it.copy(homeReleases = v) } }
    Toggle("Automatische Playlists", "Zum Beispiel deine Top 50 diesen Monat", s.homeAuto) { v -> set { it.copy(homeAuto = v) } }
}
