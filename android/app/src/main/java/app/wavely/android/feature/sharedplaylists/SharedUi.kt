package app.wavely.android.feature.sharedplaylists

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.wavely.android.AppGraph
import app.wavely.android.core.ui.Icons
import app.wavely.android.core.ui.ListRow
import app.wavely.android.core.ui.SectionTitle
import app.wavely.android.core.ui.colors
import app.wavely.android.feature.playlists.ConfirmDialog
import app.wavely.android.feature.playlists.Item
import app.wavely.android.feature.playlists.Member
import app.wavely.android.feature.playlists.MenuEntry
import app.wavely.android.feature.playlists.Playlist
import app.wavely.android.feature.playlists.Shared
import app.wavely.android.feature.playlists.songs
import app.wavely.android.navigation.Nav

private val feature = SharedPlaylistsFeature

/** Rückfrage, die auf der Playlist-Seite gerade offen ist */
sealed interface SharedAsk {
    data object Invite : SharedAsk
    data object End : SharedAsk
    data object Delete : SharedAsk
    data object Leave : SharedAsk
    data class Remove(val who: Member) : SharedAsk
}

/** „Lea und Max“, „Lea, Max und Tom“ */
fun namesText(names: List<String>) = if (names.size < 2) names.joinToString("") else names.dropLast(1).joinToString(", ") + " und " + names.last()

/** Wer den Song hinzugefügt hat (`null`: keine gemeinsame Playlist) */
fun addedByText(item: Item, me: String): String? = when (item.addedBy) {
    "" -> null
    me -> "von dir"
    else -> "von ${item.addedByName.ifEmpty { "Jemand" }}"
}

/** Einträge im Menü der Playlist-Seite */
@Composable
fun sharedMenu(graph: AppGraph, playlist: Playlist, me: String, ask: (SharedAsk) -> Unit): List<MenuEntry> {
    val session by graph.account.session.collectAsStateWithLifecycle()
    val s = playlist.shared
    if (session == null) return emptyList()
    val invite = MenuEntry(if (s == null) "Gemeinsam bearbeiten" else "Freund einladen", Icons.Group) { ask(SharedAsk.Invite) }
    return when {
        s == null -> listOf(invite)
        s.isOwner(me) -> listOf(
            invite,
            if (s.mode == Shared.MODE_EDIT) MenuEntry("Nur Hinzufügen erlauben", Icons.Edit) { feature.act(graph) { setMode(playlist.id, Shared.MODE_ADD) } }
            else MenuEntry("Alles bearbeiten erlauben", Icons.Edit) { feature.act(graph) { setMode(playlist.id, Shared.MODE_EDIT) } },
            MenuEntry("Freigabe beenden", Icons.Close) { ask(SharedAsk.End) },
        )
        else -> listOf(MenuEntry("Playlist verlassen", Icons.Close) { ask(SharedAsk.Leave) })
    }
}

/** Zeile unter dem Kopf: mit wem, und was ich darf */
@Composable
fun SharedInfo(graph: AppGraph, shared: Shared, me: String) {
    LaunchedEffect(Unit) { feature.watch(graph) }
    val others = shared.members.filter { it.uid != me }.map { it.name }
    val title = if (others.isEmpty()) "Noch niemand hat angenommen" else "Gemeinsam mit ${namesText(others)}"
    val rights = when {
        shared.isOwner(me) -> SharedLists.rightsText(shared.mode)
        shared.canEdit(me) -> "Du darfst Songs hinzufügen, entfernen und verschieben"
        else -> "Du darfst Songs hinzufügen und deine eigenen wieder entfernen"
    }
    ListRow(Icons.Group, title, rights)
}

/** Mitglieder und Eingeladene unter den Songs */
fun LazyListScope.sharedMembers(playlist: Playlist, shared: Shared, me: String, ask: (SharedAsk) -> Unit) {
    item(key = "members") { SectionTitle("Mitglieder") }
    val owner = shared.isOwner(me)
    items(shared.members, key = { "member:${it.uid}" }) { m ->
        val role = if (m.uid == shared.owner) "Besitzer" else "Mitglied"
        ListRow(null, if (m.uid == me) "${m.name} (du)" else m.name, "$role · ${songs(playlist.items.count { it.addedBy == m.uid })} hinzugefügt") {
            if (owner && m.uid != me) TextButton({ ask(SharedAsk.Remove(m)) }) { Text("Entfernen", color = colors.accent) }
        }
    }
    items(shared.invited, key = { "invited:${it.uid}" }) { m ->
        ListRow(null, m.name, "Eingeladen · wartet auf Antwort") {
            if (owner) TextButton({ ask(SharedAsk.Remove(m)) }) { Text("Zurückziehen", color = colors.accent) }
        }
    }
}

@Composable
fun SharedDialog(graph: AppGraph, nav: Nav, playlist: Playlist, ask: SharedAsk, close: () -> Unit) {
    val (id, name) = playlist
    when (ask) {
        SharedAsk.Invite -> InviteDialog(graph, playlist, close)
        SharedAsk.End -> ConfirmDialog(
            "Freigabe beenden?", "„$name“ bleibt mit allen Songs deine Playlist. Die anderen Mitglieder haben sie danach nicht mehr.", "Freigabe beenden",
            { feature.act(graph) { end(id, delete = false) } }, close,
        )
        SharedAsk.Delete -> ConfirmDialog("Gemeinsame Playlist löschen?", "„$name“ wird für alle Mitglieder gelöscht.", "Löschen", {
            nav.back()
            feature.act(graph) { end(id, delete = true) }
        }, close)
        SharedAsk.Leave -> ConfirmDialog("Playlist verlassen?", "Du hast „$name“ danach nicht mehr. Zurück geht es nur mit einer neuen Einladung.", "Verlassen", {
            nav.back()
            feature.act(graph) { leave(id) }
        }, close)
        is SharedAsk.Remove -> ConfirmDialog(
            if (playlist.shared?.invited?.contains(ask.who) == true) "Einladung zurückziehen?" else "${ask.who.name} entfernen?",
            "${ask.who.name} hat „$name“ danach nicht mehr. Hinzugefügte Songs bleiben.", "Entfernen",
            { feature.act(graph) { removeMember(id, ask.who) } }, close,
        )
    }
}

@Composable
private fun InviteDialog(graph: AppGraph, playlist: Playlist, close: () -> Unit) {
    val friends by feature.friends.friends.collectAsStateWithLifecycle()
    val s = playlist.shared
    val there = s?.let { it.members + it.invited }.orEmpty().mapTo(HashSet()) { it.uid }
    val open = if (there.size >= SharedCloud.MAX_MEMBERS) emptyList() else friends.filter { it.uid !in there }
    AlertDialog(
        onDismissRequest = close,
        containerColor = colors.surface,
        title = { Text("Wen einladen?") },
        text = {
            Column {
                if (s == null) Text("Freunde können dann Songs hinzufügen. Was sie sonst dürfen, stellst du danach ein.", color = colors.textDim)
                if (open.isEmpty()) {
                    Text(
                        when {
                            there.size >= SharedCloud.MAX_MEMBERS -> "Mehr als ${SharedCloud.MAX_MEMBERS} Personen gehen nicht."
                            friends.isEmpty() -> "Du hast noch keine Freunde bei Wavely hinzugefügt."
                            else -> "Alle deine Freunde sind schon dabei."
                        },
                    )
                }
                LazyColumn {
                    items(open, key = { it.uid }) { f ->
                        ListRow(Icons.Person, f.name, onClick = {
                            close()
                            feature.act(graph) { invite(playlist.id, f) }
                        })
                    }
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Abbrechen", color = colors.textDim) } },
    )
}

/** Offene Einladungen (in der Bibliothek über den Playlists) */
@Composable
fun SharedInvitations(graph: AppGraph, nav: Nav) {
    val invitations by feature.friends.invitations.collectAsStateWithLifecycle()
    Column {
        invitations.forEach { i ->
            ListRow(Icons.Group, "„${i.name}“", "${i.fromName} lädt dich zu dieser Playlist ein") {
                TextButton({ feature.answer(graph, nav, i, false) }) { Text("Ablehnen", color = colors.textDim) }
                TextButton({ feature.answer(graph, nav, i, true) }) { Text("Annehmen", color = colors.accent) }
            }
        }
    }
}
