package app.wavely.android.feature.sharedplaylists

import app.wavely.android.account.Doc
import app.wavely.android.account.Filter
import app.wavely.android.account.Firestore
import app.wavely.android.account.Write
import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.str
import app.wavely.android.feature.playlists.Item
import app.wavely.android.feature.playlists.Member
import app.wavely.android.feature.playlists.Shared
import app.wavely.android.feature.playlists.SharedOp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * Dokumente und Schreibvorgänge gemeinsamer Playlists, genau wie in `native/src/shared.rs`:
 * `sharedPlaylists/{id}` mit Name, Mitgliedern und Rechten, darunter `items/{id}` für jeden Song.
 */
object SharedCloud {
    const val COLLECTION = "sharedPlaylists"

    /** Mit Besitzer und Eingeladenen */
    const val MAX_MEMBERS = 20
    const val MAX_ITEMS = 2000

    /** Stand von `rev`, solange die Songs noch hochgeladen werden: so eine Playlist gilt noch nicht als geteilt */
    const val NOT_READY = -1L

    private val EMPTY = JsonObject(emptyMap())

    private fun path(id: String) = "$COLLECTION/$id"
    private fun itemPath(id: String, item: String) = "$COLLECTION/$id/items/$item"

    // --- Lesen --------------------------------------------------------------------------

    class SharedDoc(val id: String, val name: String, val shared: Shared, val createdAt: Long)

    fun parse(doc: Doc): SharedDoc {
        val v = doc.data
        fun members(key: String) = v.list(key).mapNotNull { it.str() }.distinct()
            .map { uid -> Member(uid, v.str("names", uid)?.ifEmpty { null } ?: "Jemand") }
        val owner = v.str("owner").orEmpty()
        val members = members("members").sortedBy { it.uid != owner }
        return SharedDoc(
            doc.id,
            v.str("name").orEmpty(),
            Shared(
                owner, members,
                invited = members("invited").filter { i -> members.none { it.uid == i.uid } },
                mode = if (v.str("mode") == Shared.MODE_EDIT) Shared.MODE_EDIT else Shared.MODE_ADD,
                rev = v.str("rev")?.toLongOrNull() ?: 0,
            ),
            v.str("createdAt")?.toLongOrNull() ?: 0,
        )
    }

    fun parseItem(doc: Doc): Item? {
        val v = doc.data
        val track = runCatching { AppJson.decodeFromJsonElement<Track>(v.at("track")!!) }.getOrNull()?.takeIf { it.id.isNotEmpty() } ?: return null
        return Item(
            doc.id, v.str("addedAt")?.toLongOrNull() ?: 0, track.copy(path = null),
            v.str("addedBy").orEmpty(), v.str("addedByName").orEmpty(), v.str("pos")?.toDoubleOrNull() ?: 0.0,
        )
    }

    suspend fun items(db: Firestore, id: String): List<Item> = db.list("${path(id)}/items").mapNotNull(::parseItem)

    suspend fun query(db: Firestore, uid: String): List<SharedDoc> =
        db.query(COLLECTION, listOf(Filter("members", "ARRAY_CONTAINS", JsonPrimitive(uid)))).map(::parse)

    suspend fun get(db: Firestore, id: String): SharedDoc? = db.get(path(id))?.let { parse(Doc(id, it)) }

    // --- Schreiben ----------------------------------------------------------------------

    /** Die Regeln erlauben höchstens 60 Zeichen */
    private fun name(text: String) = JsonPrimitive(text.take(60))

    /** Bei lokalen Dateien ist die ID der Pfad: beides bleibt privat */
    fun forFriend(track: Track): Track =
        track.copy(path = null, id = if (track.source == Track.LOCAL && !track.id.startsWith("local-")) "local-${hash(track.id)}" else track.id)

    /** Wie `fnv_hash` in `native/src/account.rs` */
    private fun hash(text: String) = text.fold(0x811c9dc5.toInt()) { h, c -> (h xor c.code) * 0x01000193 }.toUInt().toString(36)

    private fun itemValue(item: Item) = buildJsonObject {
        put("track", AppJson.encodeToJsonElement(forFriend(item.track)))
        put("addedBy", item.addedBy)
        put("addedByName", name(item.addedByName))
        put("addedAt", item.addedAt)
        put("pos", item.pos)
    }

    /** Nur an Listen und Zählern drehen, sonst nichts anfassen */
    private fun touch(id: String) = Write.merge(path(id), EMPTY, emptyList()).onlyIfExists(true)

    /** Änderungszähler hoch: ohne Konflikt, auch wenn andere gleichzeitig zählen */
    fun bump(id: String) = touch(id).increment("rev", 1)

    private fun withName(id: String, who: Member) =
        Write.merge(path(id), JsonObject(mapOf("names" to JsonObject(mapOf(who.uid to name(who.name))))), listOf(Write.field("names", who.uid))).onlyIfExists(true)

    fun create(id: String, name: String, shared: Shared, createdAt: Long) = Write.set(
        path(id),
        buildJsonObject {
            put("owner", shared.owner)
            put("name", name.take(200))
            put("members", JsonArray(shared.members.map { JsonPrimitive(it.uid) }))
            put("names", JsonObject((shared.members + shared.invited).associate { it.uid to name(it.name) }))
            put("invited", JsonArray(shared.invited.map { JsonPrimitive(it.uid) }))
            put("mode", shared.mode)
            put("rev", shared.rev)
            put("createdAt", createdAt)
        },
    ).onlyIfExists(false)

    fun item(id: String, item: Item) = Write.set(itemPath(id, item.id), itemValue(item))

    /** Einladung annehmen: sich selbst eintragen */
    fun join(id: String, me: Member) = JsonPrimitive(me.uid).let { withName(id, me).appendMissing("members", listOf(it)).removeFromArray("invited", listOf(it)) }

    fun invite(id: String, friend: Member) = withName(id, friend).appendMissing("invited", listOf(JsonPrimitive(friend.uid)))

    /** Aus den Listen [fields] (`members`, `invited`) austragen */
    fun out(id: String, uid: String, vararg fields: String) = fields.fold(touch(id)) { w, f -> w.removeFromArray(f, listOf(JsonPrimitive(uid))) }

    fun set(id: String, field: String, value: String) = Write.merge(path(id), JsonObject(mapOf(field to JsonPrimitive(value)))).onlyIfExists(true)

    /** Alle Songs und dann die Playlist selbst löschen (nur der Besitzer) */
    suspend fun deleteAll(db: Firestore, id: String) =
        db.commit(db.list("${path(id)}/items").map { Write.delete(itemPath(id, it.id)) } + Write.delete(path(id)))

    /**
     * Vorgemerkte Änderungen einer Playlist in zwei Gruppen: Hinzufügen/Entfernen/Umbenennen und
     * Verschieben. Letzteres scheitert, wenn jemand den Song gerade entfernt hat, und soll den Rest dann
     * nicht mitreißen. Der zweite Wert sagt, ob die Gruppe `rev` hochzählt.
     */
    fun writes(id: String, ops: List<SharedOp>): List<Pair<List<Write>, Boolean>> {
        val (moves, main) = ops.partition { it is SharedOp.Pos }
        return listOf(main, moves).map { group ->
            val writes = group.map { op ->
                when (op) {
                    is SharedOp.Add -> item(id, op.item).onlyIfExists(false)
                    is SharedOp.Remove -> Write.delete(itemPath(id, op.item))
                    is SharedOp.Rename -> set(id, "name", op.name.take(200))
                    is SharedOp.Pos -> Write.merge(itemPath(id, op.item), JsonObject(mapOf("pos" to JsonPrimitive(op.pos)))).onlyIfExists(true)
                }
            }
            val counts = group.any { it !is SharedOp.Rename }
            (if (counts) writes + bump(id) else writes) to counts
        }
    }
}
