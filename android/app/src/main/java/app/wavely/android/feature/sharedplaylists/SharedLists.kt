package app.wavely.android.feature.sharedplaylists

import android.util.Log
import app.wavely.android.account.Firestore
import app.wavely.android.core.Cause
import app.wavely.android.core.WavelyException
import app.wavely.android.core.model.Track
import app.wavely.android.feature.friends.forFriend
import app.wavely.android.feature.playlists.Item
import app.wavely.android.feature.playlists.Member
import app.wavely.android.feature.playlists.Playlist
import app.wavely.android.feature.playlists.PlaylistStore
import app.wavely.android.feature.playlists.Playlists
import app.wavely.android.feature.playlists.Shared
import app.wavely.android.feature.playlists.SharedOp
import app.wavely.android.feature.playlists.touched
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Fehler mit fertigem Satz für die Oberfläche */
class SharedException(message: String) : IOException(message)

/**
 * Gemeinsame Playlists mit der Cloud abgleichen und verwalten (Ablauf wie in `native/src/shared.rs`).
 * Jede Änderung geht einzeln hinaus und zählt `rev` hoch; Songs werden nur neu geholt, wenn sich `rev`
 * geändert hat. Aktionen liefern den Satz, der danach angezeigt wird.
 */
class SharedLists(
    private val store: PlaylistStore,
    private val db: Firestore,
    private val link: () -> FriendLink,
    private val session: () -> Member?,
    private val notice: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Alles nacheinander, sonst überholt ein alter Stand einen neuen */
    private val lock = Mutex()

    private fun me() = session() ?: throw SharedException("Melde dich zuerst mit deinem Wavely-Konto an (Profil).")

    private fun playlist(id: String) = store.value[id] ?: throw SharedException("Die Playlist gibt es nicht mehr.")

    /** Nur übernehmen, solange noch dieselbe Person angemeldet ist */
    private fun apply(me: Member, change: (Playlists) -> Playlists) = store.apply { if (session()?.uid == me.uid) change(it) else it }

    /** Wie [apply], betrifft aber auch die eigenen Playlists in der Cloud: gleich abgleichen */
    private fun edit(me: Member, change: (Playlists) -> Playlists) = store.edit { if (session()?.uid == me.uid) change(it) else it }

    // --- Abgleich -----------------------------------------------------------------------

    /** Erst eigene Änderungen hochladen, dann Neues holen; [force] wird auf jeden Fall neu geladen */
    suspend fun sync(force: String? = null) = lock.withLock { syncNow(force) }

    private suspend fun syncNow(force: String? = null) {
        val me = session() ?: return
        flush(me)
        val (unready, ready) = SharedCloud.query(db, me.uid).partition { it.shared.rev == SharedCloud.NOT_READY }
        val remote = ready.associateBy { it.id }
        // Meine, und hier noch geteilt: Die Freigabe wurde beendet
        for (d in unready) if (d.shared.isOwner(me.uid) && store.value[d.id]?.shared != null) edit(me) { it.own(d.id) }
        val before = store.value
        apply(me) { it.withShared(remote.values, force) }
        for (p in before.list) {
            if (p.shared?.isOwner(me.uid) == false && store.value[p.id] == null) notice("„${p.name}“ wird nicht mehr mit dir geteilt")
        }
        for (p in store.value.list) {
            val rev = remote[p.id]?.shared?.rev ?: continue
            if (p.shared?.rev == rev) continue
            val items = SharedCloud.items(db, p.id)
            apply(me) { s ->
                // Inzwischen hier geändert: erst hochladen, dann beim nächsten Mal übernehmen
                if (s.ops.any { it.playlist == p.id }) s else s.setSharedItems(p.id, withLocalFiles(items, s[p.id]), rev, now())
            }
        }
    }

    /** Name, Mitglieder und Rechte aus der Cloud; was dort fehlt, wird nicht mehr geteilt */
    private fun Playlists.withShared(remote: Collection<SharedCloud.SharedDoc>, force: String?): Playlists {
        val docs = remote.associateBy { it.id }
        val pending = ops.mapTo(HashSet()) { it.playlist }
        val kept = list.mapNotNull { p ->
            val doc = docs[p.id] ?: return@mapNotNull p.takeIf { it.shared == null || it.id in pending }
            // -1: Songs müssen noch geholt werden
            val rev = p.shared?.rev?.takeIf { p.id != force } ?: UNLOADED
            // Umbenannt und noch nicht hochgeladen: der Name von hier gilt
            val name = if (ops.any { it is SharedOp.Rename && it.playlist == p.id }) p.name else doc.name
            p.copy(name = name, shared = doc.shared.copy(rev = rev))
        }
        val known = list.mapTo(HashSet()) { it.id }
        val new = remote.filter { it.id !in known }.map { d ->
            Playlist(d.id, d.name, createdAt = d.createdAt.takeIf { it > 0 } ?: now(), updatedAt = now(), shared = d.shared.copy(rev = UNLOADED))
        }
        return copy(list = if (new.isEmpty()) kept else (kept + new).sortedByDescending { it.createdAt })
    }

    /** Eigene lokale Dateien bleiben abspielbar, obwohl ihr Pfad nicht in der Cloud steht */
    private fun withLocalFiles(items: List<Item>, here: Playlist?): List<Item> {
        val local = here?.items.orEmpty().filter { it.track.source == Track.LOCAL }.associateBy { it.id }
        if (local.isEmpty()) return items
        return items.map { i -> local[i.id]?.track?.takeIf { forFriend(it).id == i.track.id }?.let { i.copy(track = it) } ?: i }
    }

    /** Vorgemerkte Änderungen hochladen. Abgelehntes wird verworfen und die Playlist neu geladen. */
    private suspend fun flush(me: Member) {
        val ops = store.value.ops
        for ((id, group) in ops.groupBy { it.playlist }) {
            for ((index, part) in SharedCloud.writes(id, group).withIndex()) {
                val (writes, counts) = part
                if (writes.isEmpty()) continue
                val sent = group.filter { (it is SharedOp.Pos) == (index == 1) }
                var rev: (Long) -> Long = { if (counts && it >= 0) it + 1 else it }
                try {
                    db.commit(writes)
                } catch (e: IOException) {
                    if (!refused(e)) throw e
                    val arrived = if (e.message?.contains("already exists") == true) alreadyThere(id, sent) else emptyList()
                    if (arrived.isNotEmpty()) {
                        apply(me) { s -> s.copy(ops = s.ops.minusFirst(arrived)).edit(id) { p -> p.copy(shared = p.shared?.copy(rev = UNLOADED)) } }
                        return flush(me)
                    }
                    Log.w("Wavely", "Gemeinsame Playlist: Änderung abgelehnt", e)
                    notice("Die Änderung an „${store.value[id]?.name.orEmpty()}“ ging nicht – die Playlist wird neu geladen.")
                    rev = { UNLOADED }
                }
                // Eigene Änderungen mitzählen, dann muss nicht deswegen neu geladen werden
                apply(me) { s -> s.copy(ops = s.ops.minusFirst(sent)).edit(id) { p -> p.copy(shared = p.shared?.let { it.copy(rev = rev(it.rev)) }) } }
            }
        }
    }

    /** Songs, die beim letzten Versuch doch angekommen sind (nur die Antwort ging verloren) */
    private suspend fun alreadyThere(id: String, ops: List<SharedOp>): List<SharedOp> {
        val there = SharedCloud.items(db, id).mapTo(HashSet()) { it.id }
        return ops.filter { it is SharedOp.Add && it.item.id in there }
    }

    // --- Aktionen -----------------------------------------------------------------------

    /** Freund einladen; eine eigene Playlist wird dabei zur gemeinsamen */
    suspend fun invite(id: String, friend: Member): String = lock.withLock {
        val me = me()
        link().check(friend)
        val p = playlist(id)
        val s = p.shared
        when {
            s == null -> share(p, me, friend)
            !s.isOwner(me.uid) -> throw SharedException("Nur wer die Playlist erstellt hat, kann einladen.")
            s.members.any { it.uid == friend.uid } -> return "${friend.name} ist schon dabei"
            s.invited.none { it.uid == friend.uid } -> {
                if (s.members.size + s.invited.size >= SharedCloud.MAX_MEMBERS) throw SharedException("Höchstens ${SharedCloud.MAX_MEMBERS} Personen pro Playlist.")
                db.commit(SharedCloud.invite(id, friend))
                editShared(me, id) { it.copy(invited = it.invited.filter { m -> m.uid != friend.uid } + friend) }
            }
        }
        link().invite(me, friend, id, p.name)
        "${friend.name} zu „${p.name}“ eingeladen"
    }

    private suspend fun share(p: Playlist, me: Member, friend: Member) {
        if (p.items.size > SharedCloud.MAX_ITEMS) throw SharedException("Gemeinsame Playlists können höchstens ${SharedCloud.MAX_ITEMS} Songs haben.")
        val shared = Shared(me.uid, listOf(me), listOf(friend), rev = SharedCloud.NOT_READY)
        val create = SharedCloud.create(p.id, p.name, shared, p.createdAt)
        try {
            db.commit(create)
        } catch (e: IOException) {
            // Ein früherer Versuch blieb auf halbem Weg stehen: weg damit und noch einmal
            if (!refused(e) || SharedCloud.get(db, p.id)?.shared?.rev != SharedCloud.NOT_READY) throw e
            SharedCloud.deleteAll(db, p.id)
            db.commit(create)
        }
        val uploaded = p.items.mapIndexed { i, item -> item.copy(addedBy = me.uid, addedByName = me.name, pos = i + 1.0) }
        try {
            db.commit(uploaded.map { SharedCloud.item(p.id, it) })
            db.commit(SharedCloud.bump(p.id))
        } catch (e: Exception) {
            withContext(NonCancellable) { runCatching { SharedCloud.deleteAll(db, p.id) } }
            throw e
        }
        edit(me) { s ->
            val here = s[p.id] ?: return@edit s
            // Während des Hochladens hier geändert: als Änderungen nachreichen
            val byId = uploaded.associateBy { it.id }
            val ops = mutableListOf<SharedOp>()
            val items = mutableListOf<Item>()
            for (item in here.items) {
                items += byId[item.id] ?: item.copy(addedBy = me.uid, addedByName = me.name, pos = (items.lastOrNull()?.pos ?: 0.0) + 0.5).also { ops += SharedOp.Add(p.id, it) }
            }
            val still = here.items.mapTo(HashSet()) { it.id }
            uploaded.filter { it.id !in still }.forEach { ops += SharedOp.Remove(p.id, it.id) }
            if (here.name != p.name) ops += SharedOp.Rename(p.id, here.name)
            // Unter den eigenen Playlists in der Cloud gilt sie als gelöscht: sie liegt jetzt woanders
            val at = here.touched(now())
            s.edit(p.id) { it.copy(items = items, shared = shared.copy(rev = 0), updatedAt = at) }.copy(deleted = s.deleted + (p.id to at), ops = s.ops + ops)
        }
    }

    suspend fun setMode(id: String, mode: String): String = lock.withLock {
        val me = me()
        db.commit(SharedCloud.set(id, "mode", mode))
        editShared(me, id) { it.copy(mode = mode) }
        rightsText(mode)
    }

    /** Mitglied entfernen oder Einladung zurückziehen (nur der Besitzer) */
    suspend fun removeMember(id: String, who: Member): String = lock.withLock {
        val me = me()
        db.commit(SharedCloud.out(id, who.uid, "members", "invited"))
        editShared(me, id) { s -> s.copy(members = s.members.filter { it.uid != who.uid }, invited = s.invited.filter { it.uid != who.uid }) }
        "${who.name} ist nicht mehr dabei"
    }

    /** Freigabe beenden (nur der Besitzer): Die Playlist gehört wieder nur mir; mit [delete] verschwindet sie ganz */
    suspend fun end(id: String, delete: Boolean): String = lock.withLock {
        val me = me()
        val name = playlist(id).name
        // Songs, die andere gerade erst hinzugefügt haben, sollen bleiben
        if (!delete) flush(me)
        val newer = if (!delete && SharedCloud.get(db, id)?.shared?.rev != playlist(id).shared?.rev) SharedCloud.items(db, id) else null
        // Ab hier gilt sie für alle als nicht mehr geteilt; was schiefgeht, trifft nur noch Reste in der Cloud
        db.commit(SharedCloud.unshare(id, me.uid))
        edit(me) { s ->
            val here = s[id]
            when {
                here == null -> s.copy(ops = s.ops.filter { it.playlist != id })
                delete -> s.delete(id, now()).let { d -> d.copy(ops = d.ops.filter { it.playlist != id }) }
                newer != null -> s.setSharedItems(id, withLocalFiles(newer, here), 0, now()).own(id)
                else -> s.own(id)
            }
        }
        try {
            SharedCloud.deleteAll(db, id)
        } catch (e: IOException) {
            Log.w("Wavely", "Reste einer geteilten Playlist löschen", e)
        }
        if (delete) "Playlist gelöscht" else "„$name“ ist wieder nur deine Playlist"
    }

    /** Freigabe beendet: wieder eine eigene Playlist, mit allen Songs */
    private fun Playlists.own(id: String) = edit(id) { p ->
        p.copy(shared = null, updatedAt = p.touched(now()), items = p.items.map { it.copy(addedBy = "", addedByName = "", pos = 0.0) })
    }.copy(ops = ops.filter { it.playlist != id }, deleted = deleted - id)

    suspend fun leave(id: String): String = lock.withLock {
        val me = me()
        val name = playlist(id).name
        db.commit(SharedCloud.out(id, me.uid, "members"))
        apply(me) { s -> s.copy(list = s.list.filter { it.id != id }, ops = s.ops.filter { it.playlist != id }) }
        "Du hast „$name“ verlassen"
    }

    suspend fun accept(invitation: Invitation): String = lock.withLock {
        val me = me()
        try {
            db.commit(SharedCloud.join(invitation.playlist, me))
        } catch (e: IOException) {
            if (!refused(e)) throw e
            // Über ein anderes Gerät schon angenommen? Dann findet sie der Abgleich.
            syncNow(invitation.playlist)
            forget(invitation)
            if (store.value[invitation.playlist] == null) throw SharedException("Die Einladung zu „${invitation.name}“ gilt nicht mehr.")
            return "Du bist schon bei „${invitation.name}“ dabei"
        }
        forget(invitation)
        syncNow(invitation.playlist)
        "Du bist jetzt bei „${invitation.name}“ dabei"
    }

    suspend fun decline(invitation: Invitation): String = lock.withLock {
        try {
            db.commit(SharedCloud.out(invitation.playlist, me().uid, "invited"))
        } catch (e: IOException) {
            // Gilt sie schon nicht mehr, ist das egal
            if (!refused(e)) throw e
        }
        forget(invitation)
        "Einladung abgelehnt"
    }

    /** Die Antwort zählt schon; bleibt die Nachricht liegen (oder ist sie längst weg), ist das nicht schlimm */
    private suspend fun forget(invitation: Invitation) = try {
        link().forget(invitation)
    } catch (e: IOException) {
        Log.w("Wavely", "Einladung löschen", e)
        Unit
    }

    private fun editShared(me: Member, id: String, change: (Shared) -> Shared) = apply(me) { s -> s.edit(id) { p -> p.copy(shared = p.shared?.let(change)) } }

    companion object {
        private const val UNLOADED = -1L

        /** Endgültig abgelehnt (Rechte, gibt es nicht, gibt es schon) – oder nur gerade keine Verbindung? */
        fun refused(e: Exception) = e is WavelyException && e.reason == Cause.OTHER && e.message?.contains("contention") != true

        fun rightsText(mode: String) = if (mode == Shared.MODE_EDIT) "Mitglieder dürfen alles bearbeiten" else "Mitglieder dürfen nur Songs hinzufügen"

        /** Jeden Eintrag aus [gone] einmal entfernen; gleiche, die später dazukamen, bleiben */
        private fun List<SharedOp>.minusFirst(gone: List<SharedOp>) = toMutableList().also { rest -> gone.forEach(rest::remove) }
    }
}
