package app.wavely.android.feature.sharedplaylists

import app.wavely.android.feature.friends.FriendException
import app.wavely.android.feature.friends.Friends
import app.wavely.android.feature.friends.Message
import app.wavely.android.feature.playlists.Member
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Einladung zu einer gemeinsamen Playlist ([id] der Nachricht in `inbox/`) */
data class Invitation(val id: String, val fromName: String, val playlist: String, val name: String)

/**
 * Alles, was gemeinsame Playlists von der Freunde-Funktion brauchen. Eingesetzt über
 * `SharedPlaylistsFeature.friends`.
 */
interface FriendLink {
    val friends: StateFlow<List<Member>>
    val invitations: StateFlow<List<Invitation>>

    /** Freunde und Einladungen neu holen */
    suspend fun refresh(uid: String)

    /** Vor dem Einladen: wirft mit fertigem Satz, wenn der Spamschutz bremst */
    suspend fun check(friend: Member)

    /** Nachricht an [friend] schicken */
    suspend fun invite(me: Member, friend: Member, playlist: String, name: String)

    /** Einladung ist beantwortet */
    suspend fun forget(invitation: Invitation)
}

/** Über die Freunde-Funktion, mit deren Spamschutz. [service] gehört in den UI-Thread. */
class FriendsLink(private val service: Friends, scope: CoroutineScope) : FriendLink {
    override val friends = service.list.map { list -> list.map { Member(it.uid, it.name) } }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    override val invitations = service.state.map { s -> s.inbox.mapNotNull(::invitation) }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Holt die Freunde-Funktion von selbst */
    override suspend fun refresh(uid: String) = Unit

    override suspend fun check(friend: Member) = withContext(Dispatchers.Main) { service.checkAllowed(friend.uid, KIND) }

    override suspend fun invite(me: Member, friend: Member, playlist: String, name: String) = withContext(Dispatchers.Main) {
        val session = service.session?.takeIf { it.uid == me.uid } ?: throw FriendException("Bitte zuerst im Wavely-Konto anmelden.")
        service.send(session, friend.uid, KIND, buildJsonObject {
            putJsonObject("shared") {
                put("id", playlist)
                put("name", name)
            }
        })
    }

    override suspend fun forget(invitation: Invitation) = withContext(Dispatchers.Main) { service.forget(invitation.id) }

    companion object {
        private const val KIND = "shared"

        fun invitation(m: Message): Invitation? = m.shared?.takeIf { m.kind == KIND }?.let { (id, name) -> Invitation(m.id, m.fromName, id, name) }
    }
}
