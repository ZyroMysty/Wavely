package app.wavely.android.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.BuildConfig
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.store.Settings
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.Toggle
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.accents
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.parseColor
import app.wavely.android.feature.home.HomeOptions
import app.wavely.android.navigation.Nav
import app.wavely.android.navigation.Tab
import app.wavely.android.youtube.YtLoginState

/** Einstellungen. Nur was die App schon kann – Schalter ohne Wirkung gehören nicht hierher. */
object SettingsFeature : Feature {
    override val screens = listOf(
        Screen("settings") { graph, nav, _ -> SettingsScreen(graph, nav) },
        Screen("feedback") { graph, nav, _ -> FeedbackScreen(graph, nav) },
    )
    override val profileEntries = listOf(
        ProfileEntry("Einstellungen", Icons.Settings, "settings") { "Aussehen und Wiedergabe" },
        ProfileEntry("Feedback", Icons.Feedback, "feedback") { "Fehler melden oder etwas wünschen" },
    )
}

@Composable
private fun SettingsScreen(graph: AppGraph, nav: Nav) {
    val s by graph.settings.state.collectAsStateWithLifecycle()
    val login by graph.ytLogin.state.collectAsStateWithLifecycle()
    fun set(change: (Settings) -> Settings) = graph.settings.update(change)
    Column(Modifier.fillMaxSize()) {
        TopBar("Einstellungen", nav::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SectionTitle("Aussehen")
            Choice("Design", listOf("dark" to "Dunkel", "light" to "Hell", "system" to "Wie das Handy"), s.theme) { v -> set { it.copy(theme = v) } }
            AccentChoice(s.accent) { v -> set { it.copy(accent = v) } }
            Choice("Startseite beim Öffnen", Tab.entries.map { it.route to it.label }, s.startView.takeIf { v -> Tab.entries.any { it.route == v } } ?: "home") { v -> set { it.copy(startView = v) } }

            HomeOptions(graph)

            SectionTitle("Wiedergabe")
            Toggle("Autoplay", "Am Ende der Warteschlange mit passender Musik weiterspielen", s.autoplay) { v -> set { it.copy(autoplay = v) } }
            Toggle("Kluger Zufall", "Künstler abwechseln, kürzlich Gehörtes später", s.smartShuffle) { v -> set { it.copy(smartShuffle = v) } }
            Choice("Tempo", listOf(0.75f, 1f, 1.25f, 1.5f, 2f).map { it to "${it.toString().removeSuffix(".0").replace('.', ',')}×" }, s.playbackRate) { v -> set { it.copy(playbackRate = v) } }
            Toggle("Tonhöhe beibehalten", "Stimmen klingen auch bei anderem Tempo normal", s.preservePitch) { v -> set { it.copy(preservePitch = v) } }
            Toggle("Lautstärke angleichen", "Leise und laute Songs klingen gleich laut", s.normalize) { v -> set { it.copy(normalize = v) } }

            SectionTitle("YouTube Music")
            Choice("Tonqualität im WLAN", qualities, s.streamQuality) { v -> set { it.copy(streamQuality = v) } }
            Choice("Tonqualität mit mobilen Daten", qualities, s.streamQualityMobile) { v -> set { it.copy(streamQualityMobile = v) } }
            if (s.streamQuality == "premium" || s.streamQualityMobile == "premium") {
                Text(
                    if (login == YtLoginState.LOGGED_IN) "Premium braucht ein Abo von YouTube Premium. Ohne spielt Wavely in „Hoch“." else "Für Premium musst du bei YouTube Music angemeldet sein und YouTube Premium haben. Sonst spielt Wavely in „Hoch“.",
                    Modifier.padding(horizontal = 16.dp), color = colors.textDim, fontSize = 13.sp, lineHeight = 18.sp,
                )
            }
            Toggle("KI-Songs ausblenden", "Lässt vermutlich von KI erzeugte Songs in Suche, Radio und Startseite weg. Auch unbekannte Songs mit wenig Aufrufen können fehlen.", s.hideAiSongs) { v -> set { it.copy(hideAiSongs = v) } }
            Toggle("YouTube-Verlauf", "Gehörte Songs auch in deinem Verlauf bei YouTube Music eintragen, wenn du angemeldet bist", s.syncYouTubeHistory) { v -> set { it.copy(syncYouTubeHistory = v) } }

            SectionTitle("Doppelte Songs")
            Toggle("Doppelte Songs erkennen", "Hinweis, wenn derselbe Song (auch aus einer anderen Quelle) schon in der Playlist ist", s.detectDuplicates) { v -> set { it.copy(detectDuplicates = v) } }
            if (s.detectDuplicates) {
                Toggle("Doppelte zusammenfassen", "Gleiche Songs in Wavely-Playlists nur einmal zeigen", s.mergeDuplicates) { v -> set { it.copy(mergeDuplicates = v) } }
            }

            SectionTitle("Über Wavely")
            Toggle("Fehlerberichte", "Schickt bei Problemen die Fehlermeldung, die Nummer des Songs, die Version und das Handymodell an die Entwicklerin – ohne deinen Namen oder dein Konto", s.errorReports) { v -> set { it.copy(errorReports = v) } }
            ListRow(null, "Version", BuildConfig.VERSION_NAME)
            ListRow(null, "Freie Software", "Wavely für Android nutzt NewPipeExtractor (GPL-3), Media3, Jetpack Compose, Coil und OkHttp.")
        }
    }
}

private val qualities = listOf("low" to "Datensparend", "high" to "Hoch", "premium" to "Premium")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(title: String, options: List<Pair<T, String>>, selected: T, set: (T) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(title, color = colors.text, fontSize = 15.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) -> FilterChip(value == selected, { set(value) }, { Text(label) }) }
        }
    }
}

private val accentNames = listOf("Pink", "Violett", "Blau", "Türkis", "Grün", "Gelb", "Orange", "Rot")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccentChoice(selected: String, set: (String) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Akzentfarbe", color = colors.text, fontSize = 15.sp)
        FlowRow(Modifier.padding(top = 4.dp)) {
            accents.forEachIndexed { i, hex ->
                val on = hex.equals(selected, true)
                Box(
                    Modifier.size(44.dp).clip(CircleShape).clickable { set(hex) }.semantics {
                        contentDescription = accentNames[i]
                        this.selected = on
                    }.then(if (on) Modifier.border(2.dp, colors.text, CircleShape) else Modifier).padding(7.dp)
                        .background(parseColor(hex) ?: colors.accent, CircleShape),
                )
            }
        }
    }
}
