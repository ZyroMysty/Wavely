package app.wavely.android.feature.together

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.MainActivity
import app.wavely.android.core.ui.WavelyTheme
import app.wavely.android.core.ui.colors
import app.wavely.android.graph

/**
 * Einladungslink `wavely://join/CODE`. Fragt nach: Links kann jede Webseite öffnen, und der eigene
 * Song hört beim Beitreten auf.
 */
class JoinActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val code = roomCode(intent.dataString.orEmpty())
        if (code.length != 6) return open()
        setContent {
            val settings by graph.settings.state.collectAsStateWithLifecycle()
            WavelyTheme(settings) {
                AlertDialog(
                    onDismissRequest = ::finish, containerColor = colors.surface,
                    title = { Text("Zusammen hören") },
                    text = { Text("Möchtest du dem Raum $code beitreten? Du hörst dann, was dort läuft.") },
                    dismissButton = { TextButton(::finish) { Text("Abbrechen", color = colors.textDim) } },
                    confirmButton = {
                        TextButton({
                            TogetherFeature.service.join(code)
                            open()
                        }) { Text("Mithören") }
                    },
                )
            }
        }
    }

    private fun open() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
