package app.wavely.android.account

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.ProfileEntry
import app.wavely.android.core.Screen
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Wavely-Konto: anmelden, registrieren, Passwort zurücksetzen */
object AccountFeature : Feature {
    override val screens = listOf(Screen("account") { graph, nav, _ -> AccountScreen(graph, nav) })
    /** Profil-Dokument beim Start und nach dem Anmelden auffrischen */
    override fun start(graph: AppGraph) {
        if (!graph.cloudWrites) return
        graph.scope.launch {
            graph.account.session.map { it?.uid }.distinctUntilChanged().filterNotNull().collectLatest {
                try {
                    graph.account.touchProfile()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Wavely", "Profil auffrischen", e)
                }
            }
        }
    }

    override val profileEntries = listOf(
        ProfileEntry("Wavely-Konto", Icons.Person, "account") { graph ->
            graph.account.session.collectAsStateWithLifecycle().value?.name ?: "Nicht angemeldet"
        },
    )
}

private enum class Mode(val title: String, val button: String) {
    LOGIN("Anmelden", "Anmelden"),
    REGISTER("Konto erstellen", "Konto erstellen"),
    RESET("Passwort zurücksetzen", "E-Mail schicken"),
}

@Composable
private fun AccountScreen(graph: AppGraph, nav: Nav) {
    val session by graph.account.session.collectAsStateWithLifecycle()
    val now = session
    if (now == null) {
        AccountForm(graph, nav)
        return
    }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    if (renaming) RenameDialog(graph, now.name) { renaming = false }
    if (deleting) DeleteDialog(graph) { deleting = false }
    Column(Modifier.fillMaxSize()) {
        TopBar("Wavely-Konto", nav::back)
        ListRow(Icons.Person, now.name, now.email)
        ListRow(Icons.Edit, "Name ändern", onClick = { renaming = true })
        ListRow(Icons.Logout, "Abmelden", "Was auf diesem Gerät gespeichert ist, bleibt", onClick = {
            graph.account.logout()
            graph.messages.show("Vom Wavely-Konto abgemeldet")
        })
        ListRow(Icons.Trash, "Konto löschen", "Mit allen Daten in der Cloud, auch für Wavely am PC", tint = colors.accent, onClick = { deleting = true })
    }
}

@Composable
private fun AccountForm(graph: AppGraph, nav: Nav) {
    var mode by rememberSaveable { mutableStateOf(Mode.LOGIN) }
    var name by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Das Passwort nicht im gespeicherten Zustand ablegen
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun change(next: Mode) {
        mode = next
        error = null
    }

    fun submit() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                when (mode) {
                    Mode.LOGIN -> graph.account.login(email, password)
                    Mode.REGISTER -> graph.account.register(name, email, password)
                    Mode.RESET -> {
                        graph.account.resetPassword(email)
                        graph.messages.show("E-Mail ist unterwegs – schau auch im Spam-Ordner nach")
                        change(Mode.LOGIN)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? AccountException)?.message ?: "Das hat nicht geklappt – bitte später nochmal versuchen."
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar(mode.title, nav::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (mode == Mode.RESET) "Du bekommst eine E-Mail mit einem Link, über den du ein neues Passwort festlegst."
                else "Mit dem Wavely-Konto gehören deine Daten zu dir und nicht zu einem Gerät. Es ist dasselbe Konto wie in Wavely am PC.",
                Modifier.fillMaxWidth().padding(bottom = 12.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp,
            )
            if (mode == Mode.REGISTER) Field("Name", name, ContentType.PersonFullName) { name = it }
            Field("E-Mail", email, ContentType.EmailAddress, KeyboardType.Email, if (mode == Mode.RESET) ImeAction.Done else ImeAction.Next, ::submit) { email = it }
            if (mode != Mode.RESET) {
                Field("Passwort", password, if (mode == Mode.REGISTER) ContentType.NewPassword else ContentType.Password, KeyboardType.Password, ImeAction.Done, ::submit) { password = it }
            }
            error?.let { Text(it, Modifier.fillMaxWidth().padding(vertical = 4.dp), color = colors.accent, fontSize = 14.sp) }
            Spacer(Modifier.height(12.dp))
            val filled = email.isNotBlank() && (mode == Mode.RESET || password.isNotEmpty())
            PrimaryButton(if (busy) "Einen Moment …" else mode.button, ::submit, Modifier.fillMaxWidth(), enabled = filled && !busy)
            Spacer(Modifier.height(8.dp))
            if (mode == Mode.LOGIN) {
                TextButton({ change(Mode.REGISTER) }) { Text("Noch kein Konto? Jetzt erstellen") }
                TextButton({ change(Mode.RESET) }) { Text("Passwort vergessen?", color = colors.textDim) }
            } else {
                TextButton({ change(Mode.LOGIN) }) { Text("Zurück zur Anmeldung") }
            }
        }
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    type: ContentType,
    keyboard: KeyboardType = KeyboardType.Text,
    action: ImeAction = ImeAction.Next,
    onDone: () -> Unit = {},
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth().padding(bottom = 10.dp).semantics { contentType = type },
    label = { Text(label) }, singleLine = true,
    visualTransformation = if (keyboard == KeyboardType.Password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
    keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = action),
    keyboardActions = KeyboardActions(onDone = { onDone() }),
)
