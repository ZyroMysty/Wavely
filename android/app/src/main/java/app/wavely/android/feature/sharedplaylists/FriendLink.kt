package app.wavely.android.feature.sharedplaylists

import app.wavely.android.account.Filter
import app.wavely.android.account.Firestore
import app.wavely.android.account.Write
import app.wavely.android.core.list
import app.wavely.android.core.str
import app.wavely.android.feature.playlists.Member
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Einladung zu einer gemeinsamen Playlist ([id] der Nachricht in `inbox/`) */
data class Invitation(val id: String, val fromName: String, val playlist: String, val name: String)

/**
 * Alles, was gemeinsame Playlists von der Freunde-Funktion brauchen. Eingesetzt über
 * `SharedPlaylistsFeature.friends`; ohne gilt [CloudFriends].
 */
interface FriendLink {
    val friends: StateFlow<List<Member>>
    val invitations: StateFlow<List<Invitation>>

    /** Freunde und Einladungen neu holen */
    suspend fun refresh(uid: String)

    /** Vor dem Einladen: wirft mit fertigem Satz, wenn der Spamschutz bremst */
    fun check(friend: Member)

    /** Nachricht an [friend] schicken */
    suspend fun invite(me: Member, friend: Member, playlist: String, name: String)

    /** Einladung ist beantwortet */
    suspend fun forget(invitation: Invitation)
}

/** Direkt aus Firestore, ohne Spamschutz – nur, bis die Freunde-Funktion angeschlossen ist */
class CloudFriends(private val db: Firestore, private val now: () -> Long = System::currentTimeMillis) : FriendLink {
    override val friends = MutableStateFlow(emptyList<Member>())
    override val invitations = MutableStateFlow(emptyList<Invitation>())

    override suspend fun refresh(uid: String) {
        friends.value = db.query("friendships", listOf(Filter("members", "ARRAY_CONTAINS", JsonPrimitive(uid)))).mapNotNull { d ->
            d.data.list("members").firstNotNullOfOrNull { m -> m.str()?.takeIf { it != uid } }?.let { Member(it, d.data.str("names", it) ?: "Jemand") }
        }.sortedBy { it.name.lowercase() }
        invitations.value = db.query("inbox", listOf(Filter("to", "EQUAL", JsonPrimitive(uid)))).filter { it.data.str("kind") == "shared" }.mapNotNull { d ->
            d.data.str("shared", "id")?.let { Invitation(d.id, d.data.str("fromName") ?: "Jemand", it, d.data.str("shared", "name").orEmpty()) }
        }
    }

    override fun check(friend: Member) = Unit

    override suspend fun invite(me: Member, friend: Member, playlist: String, name: String) {
        val message = buildJsonObject {
            put("kind", "shared")
            put("from", me.uid)
            put("fromName", me.name.take(60))
            put("to", friend.uid)
            put("at", now())
            putJsonObject("shared") {
                put("id", playlist)
                put("name", name)
            }
        }
        db.commit(Write.set("inbox/${UUID.randomUUID()}", message).onlyIfExists(false))
    }

    override suspend fun forget(invitation: Invitation) {
        invitations.value -= invitation
        db.commit(Write.delete("inbox/${invitation.id}"))
    }
}
