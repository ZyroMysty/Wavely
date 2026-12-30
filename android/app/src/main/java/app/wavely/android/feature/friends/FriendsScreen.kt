package app.wavely.android.feature.friends

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.model.Track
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
import app.wavely.android.feature.together.TogetherFeature
import app.wavely.android.navigation.Nav
import app.wavely.android.player.PlayQueue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Eintrag in einem Aktionsblatt */
class SheetAction(val label: String, val icon: ImageVector?, val run: () -> Unit)

private class Sheet(val title: String, val subtitle: String?, val actions: List<SheetAction>)

@Composable
fun FriendsScreen(graph: AppGraph, nav: Nav, friends: Friends) {
    val s by friends.state.collectAsStateWithLifecycle()
    val session by friends.login.collectAsStateWithLifecycle()
    val settings by graph.settings.state.collectAsStateWithLifecycle()
    val player by graph.player.state.collectAsStateWithLifecycle()
    var adding by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }

    Column(Modifier.fillMaxSize()) {
        val signedIn = session != null
        TopBar("Freunde", nav::back) {
            if (signedIn) IconButton(friends::refresh) { Icon(Icons.Refresh, "Aktualisieren", tint = colors.text) }
        }
        if (!signedIn) {
            Notice(
                Icons.Group, "Melde dich zuerst an", "Für Freunde brauchst du ein Wavely-Konto – dasselbe wie am PC.",
                action = "Zur Anmeldung", onAction = { nav.go("account") },
            )
            return@Column
        }
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(friends) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { friends.watch() } }
        val now = rememberNow()

        LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
            item(key = "code") { CodeCard(graph, s.code) { adding = true } }
            s.error?.let { e ->
                item(key = "error") {
                    ListRow(Icons.Info, "Laden hat nicht geklappt", e, tint = colors.accent) { TextButton(friends::refresh) { Text("Nochmal") } }
                }
            }
            if (!s.loaded) {
                if (s.error == null) item(key = "loading") { Loading() }
                return@LazyColumn
            }

            val requests = s.inbox.filter { it.kind == "request" }
            if (requests.isNotEmpty()) {
                item(key = "requests") { SectionTitle("Anfragen") }
                items(requests, key = { it.id }) { m -> RequestRow(m, now, friends) { sheet = it } }
            }
            val mail = s.inbox.filter { messageRow(it, friends) != null }
            if (mail.isNotEmpty()) {
                item(key = "mail") { SectionTitle("Für dich") }
                items(mail, key = { it.id }) { m ->
                    val row = messageRow(m, friends) ?: return@items
                    val text = "${row.subtitle} · ${ago(m.at, now)}"
                    ListRow(row.icon, row.title, text, onClick = { sheet = Sheet(row.title, text, messageActions(graph, friends, m)) }) { More() }
                }
            }

            item(key = "friends") { SectionTitle("Deine Freunde") }
            if (s.friends.isEmpty()) {
                item(key = "none") {
                    Text(
                        "Noch keine Freunde. Schick deinen Freundescode an Freunde oder gib ihren Code bei „Freund hinzufügen“ ein.",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.textDim, fontSize = 14.sp, lineHeight = 20.sp,
                    )
                }
            }
            items(sorted(s, now), key = { it.uid }) { f ->
                val a = s.activity[f.uid]?.takeIf { it.online(now) }
                FriendRow(s.nameOf(f.uid), statusText(a, now), online = a != null, listening = a?.playing == true && a.track != null) {
                    sheet = Sheet(s.nameOf(f.uid), statusText(a, now), friendActions(graph, friends, f, a, player.track))
                }
            }

            if (s.friends.isNotEmpty() && s.scores.isNotEmpty() && settings.modules["points"] != false) {
                item(key = "ranking") { SectionTitle("Rangliste · diese Woche") }
                val me = session?.uid.orEmpty()
                items(ranking(me, s.friends, s.scores, weekKey()), key = { "rank-${it.me}-${it.place}-${it.name}" }) { RankRow(it) }
            }

            if (s.outgoing.isNotEmpty()) {
                item(key = "outgoing") { SectionTitle("Gesendete Anfragen") }
                items(s.outgoing, key = { it.id }) { m ->
                    ListRow(null, m.toName, "Wartet auf Antwort · ${ago(m.at, now)}") { TextButton({ friends.withdraw(m.to) }) { Text("Zurückziehen") } }
                }
            }

            item(key = "privacy") {
                SectionTitle("Privatsphäre")
                Toggle("Zeigen, was ich höre", "Freunde sehen deinen Song und können ihn übernehmen", settings.friendsShare, friends::setShare)
                Toggle("Unsichtbar", "Für Freunde wirkst du offline – sie sehen weder dich noch deine Songs", settings.friendsInvisible, friends::setInvisible)
            }
            if (s.blocked.isNotEmpty()) {
                item(key = "blocked") { SectionTitle("Blockiert") }
                items(s.blocked, key = { "blocked-${it.uid}" }) { b ->
                    ListRow(null, b.name, "Kann dir keine Anfragen schicken") { TextButton({ friends.unblock(b.uid) }) { Text("Freigeben") } }
                }
            }
        }
    }

    if (adding) AddDialog({ adding = false }) { friends.add(it) }
    sheet?.let { ActionSheet(it.title, it.subtitle, it.actions) { sheet = null } }
}

/** Aktuelle Zeit für „vor 5 Min.“, läuft mit */
@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    return now
}

/** Wer gerade hört zuerst, dann wer online ist, dann nach Name */
private fun sorted(s: FriendsState, now: Long): List<Friend> = s.friends.sortedWith(
    compareBy<Friend> { f ->
        val a = s.activity[f.uid]
        when {
            a == null || !a.online(now) -> 2
            a.track != null && a.playing -> 0
            else -> 1
        }
    }.thenBy { s.nameOf(it.uid).lowercase() },
)

// --- Aktionen --------------------------------------------------------------------------

private fun friendActions(graph: AppGraph, friends: Friends, f: Friend, a: Activity?, current: Track?) = buildList {
    val together = TogetherFeature.enabled(graph)
    a?.room?.takeIf { together }?.let { room -> add(SheetAction("Mithören (Zusammen hören)", Icons.Headphones) { TogetherFeature.service.join(room) }) }
    a?.track?.let { t -> add(SheetAction("Song übernehmen (an derselben Stelle)", Icons.Play) { playShared(graph, listOf(t), a.livePosition(System.currentTimeMillis())) }) }
    if (current != null) add(SheetAction("Meinen laufenden Song schicken", Icons.Share) { friends.sendTrack(f.uid, current) })
    if (together) add(SheetAction("Zum Zusammenhören einladen", Icons.Group) { TogetherFeature.invite(f.uid) })
    add(SheetAction("Freund entfernen", Icons.Trash) { friends.remove(f.uid) })
    add(SheetAction("Blockieren", Icons.Close) { friends.block(f.uid) })
}

private class MessageRow(val icon: ImageVector, val title: String, val subtitle: String)

/** `null` = nicht anzeigen (Inhalt fehlt oder niemand kann es bearbeiten) */
private fun messageRow(m: Message, friends: Friends): MessageRow? = when (m.kind) {
    "song" -> m.track?.let { MessageRow(Icons.Music, songText(it), "${m.fromName} hat dir einen Song geschickt") }
    "playlist" -> m.playlist?.let { p ->
        MessageRow(Icons.Queue, "Playlist „${p.name}“ (${p.tracks.size} ${if (p.tracks.size == 1) "Song" else "Songs"})", "${m.fromName} hat dir eine Playlist geschickt")
    }
    "invite" -> m.room?.let { MessageRow(Icons.Headphones, "${m.fromName} lädt dich zum Zusammen hören ein", "Einladung") }
    "shared" -> m.shared?.takeIf { friends.answerShared != null }?.let { (_, name) -> MessageRow(Icons.PlaylistAdd, "${m.fromName} lädt dich zur gemeinsamen Playlist „$name“ ein", "Ihr bearbeitet sie zusammen") }
    else -> null
}

private fun messageActions(graph: AppGraph, friends: Friends, m: Message) = buildList {
    m.room?.takeIf { m.kind == "invite" }?.let { room ->
        add(SheetAction("Beitreten", Icons.Headphones) {
            TogetherFeature.service.join(room)
            friends.forget(m.id)
        })
    }
    val tracks = m.track?.let(::listOf) ?: m.playlist?.tracks.orEmpty()
    if (tracks.isNotEmpty()) add(SheetAction("Abspielen", Icons.Play) { playShared(graph, tracks) })
    m.track?.let { t ->
        add(SheetAction("Als Nächstes spielen", Icons.PlayNext) {
            graph.player.add(listOf(t), next = true)
            graph.messages.show("Wird als Nächstes gespielt")
        })
    }
    m.playlist?.let { p ->
        friends.savePlaylist?.let { save ->
            add(SheetAction("Als Playlist speichern", Icons.PlaylistAdd) {
                save("${p.name} (von ${m.fromName})", p.tracks)
                friends.forget(m.id)
            })
        }
    }
    friends.answerShared?.takeIf { m.kind == "shared" }?.let { answer ->
        add(SheetAction("Annehmen", Icons.Check) { answer(m, true) })
        add(SheetAction("Ablehnen", Icons.Close) { answer(m, false) })
        return@buildList
    }
    add(SheetAction("Entfernen", Icons.Trash) { friends.forget(m.id) })
}

/** Als Mitglied in einem Raum kommt der Song in die gemeinsame Warteschlange, sonst läuft er hier los */
private fun playShared(graph: AppGraph, tracks: List<Track>, position: Double = 0.0) {
    val player = graph.player
    if (position < 5 || player.followsOther) return player.playList(tracks)
    val queue = player.state.value.queue
    player.playQueue(PlayQueue(tracks, 0, queue.shuffle, queue.repeat, original = tracks), position)
}

// --- Bausteine ---------------------------------------------------------------------------

@Composable
private fun CodeCard(graph: AppGraph, code: String?, onAdd: () -> Unit) {
    val context = LocalContext.current
    val copy = rememberCopy()
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface).padding(16.dp)) {
        Text("Dein Freundescode", color = colors.textDim, fontSize = 13.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                code?.let(::showCode) ?: "Wird erstellt …", Modifier.weight(1f),
                color = colors.text, fontSize = if (code == null) 18.sp else 26.sp, fontWeight = FontWeight.Bold, fontFamily = if (code == null) null else FontFamily.Monospace, maxLines = 1,
            )
            if (code != null) {
                TextButton({
                    copy(showCode(code))
                    graph.messages.show("Freundescode kopiert")
                }) { Text("Kopieren") }
                IconButton({ shareText(context, "Füg mich in Wavely als Freund hinzu! Mein Freundescode: ${showCode(code)}") }) { Icon(Icons.Share, "Freundescode teilen", tint = colors.text) }
            }
        }
        Text("Gib ihn an Freunde weiter – damit können sie dich hinzufügen.", Modifier.padding(bottom = 12.dp), color = colors.textDim, fontSize = 13.sp, lineHeight = 18.sp)
        PrimaryButton("Freund hinzufügen", onAdd, Modifier.fillMaxWidth(), icon = Icons.Plus)
    }
}

/** Text in die Zwischenablage */
@Composable
internal fun rememberCopy(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return { text -> scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Wavely", text))) } }
}

internal fun shareText(context: Context, text: String) =
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

@Composable
private fun RequestRow(m: Message, now: Long, friends: Friends, open: (Sheet) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(m.fromName)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(m.fromName, color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("Möchte mit dir befreundet sein · ${ago(m.at, now)}", color = colors.textDim, fontSize = 13.sp, lineHeight = 18.sp)
            }
            IconButton({ open(Sheet(m.fromName, null, listOf(SheetAction("Blockieren", Icons.Close) { friends.block(m.from) }))) }) { More() }
        }
        Row(Modifier.padding(start = 58.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("Annehmen", { friends.accept(m.from) })
            SecondaryButton("Ablehnen", { friends.decline(m.from) })
        }
    }
}

@Composable
private fun FriendRow(name: String, status: String, online: Boolean, listening: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(name, online = online)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(name, color = colors.text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, color = if (listening) colors.accent else colors.textDim, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        More()
    }
}

/** Anfangsbuchstabe im Kreis, mit Punkt für „online“ */
@Composable
internal fun Avatar(name: String, size: Dp = 44.dp, online: Boolean = false) {
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(colors.accentSoft), contentAlignment = Alignment.Center) {
            Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = colors.accent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
        if (online) Box(Modifier.align(Alignment.BottomEnd).size(14.dp).background(colors.bg, CircleShape).padding(2.dp).background(androidx.compose.ui.graphics.Color(0xFF22C55E), CircleShape))
    }
}

@Composable
private fun RankRow(r: Rank) {
    Row(
        Modifier.fillMaxWidth().then(if (r.me) Modifier.background(colors.accentSoft) else Modifier).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${r.place}.", Modifier.width(34.dp), color = colors.textDim, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(r.name, Modifier.weight(1f), color = colors.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (r.points == 1L) "1 Punkt" else "${r.points} Punkte", color = colors.textDim, fontSize = 14.sp)
    }
}

@Composable
private fun More() = Icon(Icons.More, null, tint = colors.textDim)

@Composable
internal fun Toggle(title: String, text: String?, on: Boolean, set: (Boolean) -> Unit) =
    ListRow(null, title, text, onClick = { set(!on) }) { Switch(on, set, Modifier.padding(start = 12.dp)) }

@Composable
internal fun ActionSheet(title: String, subtitle: String?, actions: List<SheetAction>, onClose: () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onClose, sheetState = state, containerColor = colors.surface) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            Text(title, color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, color = colors.textDim, fontSize = 13.sp, lineHeight = 18.sp) }
        }
        HorizontalDivider(color = colors.border)
        actions.forEach { a ->
            ListRow(a.icon, a.label, onClick = {
                scope.launch { state.hide() }.invokeOnCompletion {
                    onClose()
                    a.run()
                }
            })
        }
        Spacer(Modifier.size(8.dp))
    }
}

@Composable
private fun AddDialog(onClose: () -> Unit, onAdd: (String) -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    val ready = cleanCode(code).length == 8
    fun done() {
        if (!ready) return
        onClose()
        onAdd(code)
    }
    AlertDialog(
        onDismissRequest = onClose, containerColor = colors.surface,
        title = { Text("Freund hinzufügen") },
        text = {
            OutlinedTextField(
                code, { code = it.take(20) }, label = { Text("Freundescode") }, placeholder = { Text("ABCD-EFGH") }, singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { done() }),
            )
        },
        dismissButton = { TextButton(onClose) { Text("Abbrechen", color = colors.textDim) } },
        confirmButton = { TextButton(::done, enabled = ready) { Text("Anfrage schicken") } },
    )
}

/** „An wen?“ – für Songs und Playlists */
@Composable
internal fun PickFriendScreen(nav: Nav, friends: Friends, pick: FriendsFeature.Pick?) {
    val s by friends.state.collectAsStateWithLifecycle()
    // Nach einem Neustart der App ist die Auswahl weg
    LaunchedEffect(pick) { if (pick == null) nav.back() }
    if (pick == null) return
    Column(Modifier.fillMaxSize()) {
        TopBar(pick.title, nav::back)
        if (s.friends.isEmpty()) return@Column Notice(Icons.Group, "Noch keine Freunde", "Füge im Profil unter „Freunde“ jemanden hinzu.")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = listPadding) {
            item { SectionTitle("An wen?") }
            items(s.friends, key = { it.uid }) { f ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        nav.back()
                        pick.send(f.uid)
                    }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(f.name)
                    Text(s.nameOf(f.uid), Modifier.padding(start = 14.dp), color = colors.text, fontSize = 15.sp)
                }
            }
        }
    }
}
