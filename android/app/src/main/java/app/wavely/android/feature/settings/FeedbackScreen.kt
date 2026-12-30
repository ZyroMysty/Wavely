package app.wavely.android.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wavely.android.AppGraph
import app.wavely.android.account.FeedbackKind
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.Toggle
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Feedback an die Entwicklerin, wie der Dialog am PC */
@Composable
fun FeedbackScreen(graph: AppGraph, nav: Nav) {
    var kind by rememberSaveable { mutableStateOf(FeedbackKind.BUG) }
    var text by rememberSaveable { mutableStateOf("") }
    var contact by rememberSaveable { mutableStateOf("") }
    var withInfo by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun send() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                graph.checkCloudWrites()
                graph.reports.feedback(kind, text, contact, withInfo)
                graph.messages.show("Danke für dein Feedback!")
                nav.back()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar("Feedback", nav::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeedbackKind.entries.forEach { k -> FilterChip(k == kind, { kind = k }, { Text(k.label) }) }
                }
                OutlinedTextField(text, { text = it.take(5000) }, Modifier.fillMaxWidth().heightIn(min = 160.dp), label = { Text("Deine Nachricht") }, placeholder = { Text(kind.hint) })
                OutlinedTextField(
                    contact, { contact = it.take(200) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Kontakt für Rückfragen (freiwillig)") }, placeholder = { Text("E-Mail oder Discord-Name") },
                )
            }
            Toggle("Version und Gerät mitschicken", "Hilft beim Finden von Fehlern", withInfo) { withInfo = it }
            Column(Modifier.padding(horizontal = 16.dp)) {
                error?.let { Text(it, Modifier.padding(vertical = 8.dp), color = colors.accent, fontSize = 14.sp) }
                PrimaryButton(if (busy) "Einen Moment …" else "Senden", ::send, Modifier.fillMaxWidth().padding(top = 8.dp), enabled = text.isNotBlank() && !busy)
            }
        }
    }
}
