package app.wavely.android.feature.sharedplaylists

import android.util.Log
import app.wavely.android.AppGraph
import app.wavely.android.account.AccountException
import app.wavely.android.core.Feature
import app.wavely.android.feature.friends.FriendException
import app.wavely.android.feature.friends.FriendsFeature
import app.wavely.android.feature.playlists.Member
import app.wavely.android.feature.playlists.playlist
import app.wavely.android.feature.playlists.playlists
import app.wavely.android.feature.playlists.whileOnline
import app.wavely.android.navigation.Nav
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gemeinsame Playlists: mit Freunden Songs sammeln. Sie liegen bei den Wavely-Playlists
 * (`feature/playlists`), dieses Paket gleicht sie ab und kümmert sich um Mitglieder und Rechte.
 */
object SharedPlaylistsFeature : Feature {
    lateinit var lists: SharedLists
        private set

    /** Freundesliste und Einladungen */
    lateinit var friends: FriendLink

    override fun start(graph: AppGraph) {
        friends = FriendsLink(FriendsFeature.service, graph.scope)
        val me = { graph.account.session.value?.let { Member(it.uid, it.name) } }
        lists = SharedLists(graph.playlists, graph.account.firestore, { friends }, me, { graph.messages.show(it) })
        whileOnline(graph, 60_000, "Gemeinsame Playlists abgleichen", graph.playlists.edits.filter { graph.playlists.value.ops.isNotEmpty() }) { uid ->
            lists.sync()
            friends.refresh(uid)
        }
    }

    /** Solange eine gemeinsame Playlist offen ist, öfter nachsehen */
    suspend fun watch(graph: AppGraph) {
        while (true) {
            if (graph.account.session.value != null && graph.device.online.value) quietly { lists.sync() }
            delay(15_000)
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) = try {
        withContext(Dispatchers.Default) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Wavely", "Gemeinsame Playlists abgleichen", e)
        Unit
    }

    /** Aktion ausführen und das Ergebnis als Meldung zeigen */
    fun act(graph: AppGraph, onDone: () -> Unit = {}, action: suspend SharedLists.() -> String) {
        graph.scope.launch {
            try {
                graph.messages.show(withContext(Dispatchers.Default) { lists.action() })
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is SharedException || e is FriendException || e is AccountException) graph.messages.show(e.message!!) else graph.messages.problem("Das hat nicht geklappt", e)
            }
        }
    }

    /** Auf eine Einladung antworten (auch für den Posteingang der Freunde) */
    fun answer(graph: AppGraph, nav: Nav?, invitation: Invitation, accept: Boolean) = act(graph, { if (accept) nav?.playlist(invitation.playlist) }) {
        if (accept) accept(invitation) else decline(invitation)
    }
}
