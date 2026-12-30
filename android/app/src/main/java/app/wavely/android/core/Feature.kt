package app.wavely.android.core

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import app.wavely.android.AppGraph
import app.wavely.android.core.model.Track
import app.wavely.android.navigation.Nav

/**
 * Ein abgeschlossener Bereich der App in einem eigenen Paket. Alles, was er an anderen Stellen
 * zeigt oder tut, meldet er hier an – so muss niemand fremde Dateien ändern. Eingetragen sind die
 * Funktionen in `Features.kt`.
 */
interface Feature {
    /** Eigene Seiten */
    val screens: List<Screen> get() = emptyList()

    /** Zeilen auf der Profilseite */
    val profileEntries: List<ProfileEntry> get() = emptyList()

    /** Einmal beim Start der App; z. B. `graph.player.events` oder `graph.settings.changes` beobachten */
    fun start(graph: AppGraph) = Unit

    /** Eigene Datei zum Song (heruntergeladen); `null` = weiter wie sonst */
    suspend fun localFile(graph: AppGraph, track: Track): java.io.File? = null

    /** Zusätzliche Einträge im Menü eines Songs */
    fun trackActions(graph: AppGraph, track: Track): List<TrackAction> = emptyList()

    /** Zusätzlicher Reiter in der großen Player-Ansicht (neben der Warteschlange), z. B. Songtext */
    val playerPanel: PlayerPanel? get() = null

    /** Hinweis über dem Mini-Player, auf allen Seiten (zeigt nichts, solange es nichts zu sagen gibt) */
    val banner: (@Composable (graph: AppGraph, nav: Nav) -> Unit)? get() = null

    /** Abschnitt auf der Startseite */
    val homeSection: (@Composable (graph: AppGraph, nav: Nav) -> Unit)? get() = null
}

/** [route] wie bei Navigation Compose, Platzhalter in geschweiften Klammern: `album/{id}` */
class Screen(val route: String, val content: @Composable (graph: AppGraph, nav: Nav, args: (String) -> String) -> Unit)

class ProfileEntry(val title: String, val icon: ImageVector, val route: String, val subtitle: @Composable (graph: AppGraph) -> String)

class TrackAction(val label: String, val icon: ImageVector, val run: (Nav) -> Unit)

class PlayerPanel(val title: String, val icon: ImageVector, val content: @Composable (graph: AppGraph) -> Unit)
