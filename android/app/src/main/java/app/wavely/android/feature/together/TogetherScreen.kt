package app.wavely.android.feature.together

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.Loading
import app.wavely.android.core.ui.Notice
import app.wavely.android.core.ui.PrimaryButton
import app.wavely.android.core.ui.SecondaryButton
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.TopBar
import app.wavely.android.core.ui.colors
import app.wavely.android.core.ui.listPadding
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.friends.Toggle
import app.wavely.android.feature.friends.rememberCopy
import app.wavely.android.feature.friends.shareText
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.delay

@Composable
fun TogetherScreen(graph: AppGraph, nav: Nav, together: Together) {
    val room by together.room.collectAsStateWithLifecycle()
    val session by together.login.collectAsStateWithLifecycle()
    val busy by together.busy.collectAsStateWithLifecycle()
    val friends by FriendsFeature.service.state.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxSize().imePadding()) {
        TopBar("Zusammen hören", nav::back)
        if (session == null) {
            Notice(
                Icons.Headphones, "Melde dich zuerst an", "Zum Zusammenhören brauchst du ein Wavely-Konto – dasselbe wie am PC.",
                action = "Zur Anmeldung", onAction = { nav.go("account") },
            )
            return@Column
        }
        if (busy) return@Column Loading()
        LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
            val r = room
            if (r == null) start(together)
            else {
                room(graph, together, r)
                if (r.hosting && friends.friends.isNotEmpty()) {
                    item(key = "invite") {
                        SecondaryButton(
                            "Freund einladen", { FriendsFeature.pickFriend(nav, "Zum Zusammenhören einladen") { TogetherFeature.invite(it) } },
                            Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), icon = Icons.Group,
                        )
                    }
                }
                item(key = "leave") {
                    SecondaryButton(if (r.hosting) "Beenden" else "Verlassen", together::leave, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), icon = Icons.Close)
                }
            }
        }
    }
}

private fun LazyListScope.start(together: Together) {
    item(key = "open") {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface).padding(16.dp)) {
            Text("Raum öffnen", color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(
                "Andere hören im selben Moment dasselbe wie du – am Handy oder am PC. Du bestimmst, was sie dürfen.",
                Modifier.padding(top = 4.dp, bottom = 14.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp,
            )
            PrimaryButton("Raum öffnen", { together.open() }, Modifier.fillMaxWidth(), icon = Icons.Headphones)
        }
    }
    item(key = "join") { JoinCard(together) }
}

@Composable
private fun JoinCard(together: Together) {
    var code by rememberSaveable { mutableStateOf("") }
    val ready = roomCode(code).length == 6
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface).padding(16.dp)) {
        Text("Bei jemandem mithören", color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        OutlinedTextField(
            code, { code = it.take(40) }, Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 14.dp), label = { Text("Code oder Link") }, placeholder = { Text("ABC234") }, singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (ready) together.join(code) }),
        )
        PrimaryButton("Mithören", { together.join(code) }, Modifier.fillMaxWidth(), icon = Icons.Headphones, enabled = ready)
        TextButton({ together.join(code, Mode.REMOTE) }, Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp), enabled = ready) { Text("Nur als Fernbedienung (kein Ton hier)") }
    }
}

private fun LazyListScope.room(graph: AppGraph, together: Together, r: Room) {
    item(key = "code") {
        val context = LocalContext.current
        val copy = rememberCopy()
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface).padding(16.dp)) {
            Text(if (r.hosting) "Code für deinen Raum" else "Raum von ${r.hostName}", color = colors.textDim, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(r.code, Modifier.weight(1f), color = colors.text, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1)
                TextButton({
                    copy("wavely://join/${r.code}")
                    graph.messages.show("Einladungslink kopiert")
                }) { Text("Kopieren") }
                IconButton({ shareText(context, "Hör mit mir zusammen Musik in Wavely! Code: ${r.code}\nwavely://join/${r.code}") }) { Icon(Icons.Share, "Einladung teilen", tint = colors.text) }
            }
            Text(status(r), color = if (r.connected && !r.held) colors.textDim else colors.accent, fontSize = 13.sp, lineHeight = 18.sp)
            if (r.held) SecondaryButton("Weiter mithören", graph.player::play, Modifier.padding(top = 10.dp).fillMaxWidth(), icon = Icons.Play)
        }
    }
    item(key = "people") {
        // Wer lange still ist, verschwindet von selbst
        var round by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            while (true) {
                delay(10_000)
                round++
            }
        }
        SectionTitle("Wer ist dabei")
        val list = remember(r, round) { people(r) }
        list.forEachIndexed { i, p ->
            ListRow(if (i == 0) Icons.Radio else when (p.mode) {
                Mode.LISTEN -> Icons.Headphones
                Mode.REMOTE -> Icons.Computer
                null -> Icons.Group
            }, p.text)
        }
    }
    if (r.hosting) item(key = "perms") {
        SectionTitle("Was die anderen dürfen")
        Toggle("Songs hinzufügen", null, r.perms.add) { together.setPerms(r.perms.copy(add = it)) }
        Toggle("Steuern", "Play, Pause, Weiter und Spulen", r.perms.control) { together.setPerms(r.perms.copy(control = it)) }
        Toggle("Warteschlange ordnen", "Verschieben und Entfernen", r.perms.order) { together.setPerms(r.perms.copy(order = it)) }
    } else item(key = "me") {
        SectionTitle("Du")
        ListRow(Icons.Check, may(r.perms))
        Toggle("Ton auf diesem Handy", "Aus: nur Fernbedienung", r.mode == Mode.LISTEN) { together.setMode(if (it) Mode.LISTEN else Mode.REMOTE) }
    }
}

private fun status(r: Room) = when {
    !r.connected -> "Verbindung wird aufgebaut …"
    r.hosting -> "Gib den Code weiter. Alle hören, was bei dir läuft."
    r.held -> "Bei dir angehalten, bei den anderen läuft es weiter."
    r.missing -> "Diesen Song gibt es nur auf dem Gerät von ${r.hostName}."
    r.mode == Mode.REMOTE -> "Nur Fernbedienung: hier läuft kein Ton."
    else -> "Du hörst dasselbe wie ${r.hostName}."
}

internal fun may(p: Perms): String {
    val list = listOfNotNull("Songs hinzufügen".takeIf { p.add }, "steuern".takeIf { p.control }, "Warteschlange ordnen".takeIf { p.order })
    return if (list.isEmpty()) "Du darfst nur zuhören" else "Du darfst: ${list.joinToString(", ")}"
}

/** Hinweis auf der Startseite, solange ein Raum offen ist */
@Composable
internal fun RoomBanner(together: Together, onClick: () -> Unit) {
    val room by together.room.collectAsStateWithLifecycle()
    val r = room ?: return
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.accentSoft).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Headphones, null, tint = colors.accent)
        Column(Modifier.weight(1f)) {
            Text("Zusammen hören", color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(if (r.hosting) "Dein Raum ist offen · Code ${r.code}" else "Du bist bei ${r.hostName} dabei", color = colors.textDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Chevron, null, tint = colors.textDim)
    }
}
