package app.wavely.android.account

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.colors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun RenameDialog(graph: AppGraph, name: String, onClose: () -> Unit) = AccountDialog(
    graph, "Name ändern", "So sehen dich deine Freunde.", "Name", name, false, "Speichern", onClose,
) { wanted ->
    graph.account.rename(wanted)
    graph.messages.show("Name geändert")
}

@Composable
fun DeleteDialog(graph: AppGraph, onClose: () -> Unit) = AccountDialog(
    graph, "Konto löschen?",
    "Dein Konto und alles, was du darin gespeichert hast, wird endgültig gelöscht: Playlists, Hörstatistik, Punkte, Freunde und gemeinsame Playlists, die dir gehören. " +
        "Das gilt auch für Wavely am PC und lässt sich nicht rückgängig machen. Was auf diesem Gerät gespeichert ist, bleibt.",
    "Passwort", "", true, "Endgültig löschen", onClose,
) { password ->
    graph.account.delete(password)
    graph.messages.show("Dein Wavely-Konto wurde gelöscht")
}

@Composable
private fun AccountDialog(
    graph: AppGraph,
    title: String,
    text: String,
    label: String,
    initial: String,
    secret: Boolean,
    button: String,
    onClose: () -> Unit,
    run: suspend (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        busy = true
        error = null
        // Nicht mit der Seite abbrechen: Ein halb gelöschtes Konto wäre schlimmer
        graph.scope.launch {
            try {
                graph.checkCloudWrites()
                run(value)
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? AccountException)?.message ?: "Das hat nicht geklappt – bitte später nochmal versuchen."
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        containerColor = colors.surface,
        title = { Text(title) },
        text = {
            Column {
                Text(text, color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp)
                OutlinedTextField(
                    value, { value = it }, Modifier.fillMaxWidth().padding(top = 14.dp), singleLine = true, label = { Text(label) },
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
                )
                error?.let { Text(it, Modifier.padding(top = 8.dp), color = colors.accent, fontSize = 14.sp) }
            }
        },
        confirmButton = { TextButton(::submit, enabled = value.isNotBlank() && !busy) { Text(if (busy) "Einen Moment …" else button) } },
        dismissButton = { TextButton(onClose, enabled = !busy) { Text("Abbrechen", color = colors.textDim) } },
    )
}
