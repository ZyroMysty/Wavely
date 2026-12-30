package app.wavely.android.feature.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.Screen
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.features
import app.wavely.android.navigation.Nav

/** Profil: sammelt nur die Zeilen, die andere Funktionen über `profileEntries` anmelden */
object ProfileFeature : Feature {
    override val screens = listOf(Screen("profile") { graph, nav, _ -> ProfileScreen(graph, nav) })
}

@Composable
private fun ProfileScreen(graph: AppGraph, nav: Nav) {
    Column(Modifier.fillMaxSize()) {
        TopBar("Profil", null)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            features.flatMap { it.profileEntries }.forEach { e ->
                ListRow(e.icon, e.title, e.subtitle(graph), onClick = { nav.go(e.route) }) { Icon(Icons.Chevron, null, tint = colors.textDim) }
            }
        }
    }
}
