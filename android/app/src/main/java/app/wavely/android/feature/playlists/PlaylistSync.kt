package app.wavely.android.feature.playlists

import android.util.Log
import app.wavely.android.account.Doc
import app.wavely.android.account.Firestore
import app.wavely.android.account.Write
import app.wavely.android.core.Problem
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * Eigene Playlists zwischen den Geräten abgleichen: `users/{uid}/playlists/{id}`, dasselbe Format wie
 * `fetch_playlists`/`push_playlists` in `native/src/account.rs`. Die neueste Änderung gewinnt, Gelöschtes
 * bleibt als Markierung liegen. Gemeinsame Playlists haben ihren eigenen Abgleich.
 */
class PlaylistSync(private val store: PlaylistStore, private val firestore: Firestore) {
    private val lock = Mutex()

    /** Erst den Stand der Cloud übernehmen, dann hochladen, was hier neuer ist */
    suspend fun sync(uid: String) = lock.withLock {
        val docs = firestore.list("users/$uid/playlists")
        val remote = docs.mapNotNull(::parse)
        // Was sich nicht lesen lässt (neuere App?), wird auch nicht überschrieben
        val broken = docs.mapTo(HashSet()) { it.id } - remote.mapTo(HashSet()) { it.first.id }
        store.apply { it.applyRemote(remote) }
        push(uid, remote.associate { (p, _) -> p.id to p.updatedAt }, broken)
    }

    private suspend fun push(uid: String, known: Map<String, Long>, broken: Set<String>) {
        val now = store.value
        val gone = now.deleted
        if (gone.isNotEmpty()) {
            firestore.commit(gone.map { (id, at) -> Write.set("users/$uid/playlists/$id", tombstone(at)) })
            store.apply { it.copy(deleted = it.deleted - gone.filter { (id, at) -> it.deleted[id] == at }.keys) }
        }
        for (p in now.list) {
            if (p.shared != null || p.id in broken || known[p.id] == p.updatedAt) continue
            try {
                firestore.commit(Write.set("users/$uid/playlists/${p.id}", value(p)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Eine zu große Playlist darf die anderen nicht aufhalten
                if (Problem.classify(e).temporary) throw e
                Log.w("Wavely", "Playlist ${p.id} nicht hochgeladen", e)
            }
        }
    }

    companion object {
        fun parse(doc: Doc): Pair<Playlist, Boolean>? =
            runCatching { AppJson.decodeFromJsonElement<Playlist>(doc.data).copy(id = doc.id) to (doc.data.str("deleted") == "true") }.getOrNull()

        fun value(p: Playlist): JsonObject {
            // Pfade lokaler Dateien bleiben auf dem Gerät
            val cloud = p.copy(items = p.items.map { if (it.track.source == Track.LOCAL) it.copy(track = it.track.copy(path = null)) else it })
            return JsonObject((AppJson.encodeToJsonElement(cloud) as JsonObject) - "id" + ("deleted" to JsonPrimitive(false)))
        }

        fun tombstone(at: Long) = buildJsonObject {
            put("deleted", true)
            put("updatedAt", at)
            put("items", JsonArray(emptyList()))
            put("name", "")
        }
    }
}
