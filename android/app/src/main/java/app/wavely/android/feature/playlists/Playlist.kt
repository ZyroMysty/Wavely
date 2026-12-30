package app.wavely.android.feature.playlists

import app.wavely.android.core.model.Track
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wavely-Playlist: Songs aus allen Quellen gemischt. Gleiches JSON wie `Playlist` in
 * `native/src/playlists.rs` (Datei `playlists.json` und `users/{uid}/playlists/{id}`).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Playlist(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val items: List<Item> = emptyList(),
    /** Gemeinsame Playlist (mit Freunden): Mitglieder und Rechte */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val shared: Shared? = null,
) {
    val artwork: String? get() = items.firstNotNullOfOrNull { it.track.artworkUrl }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Item(
    val id: String = "",
    val addedAt: Long = 0,
    val track: Track = Track(),
    /** Gemeinsame Playlist: wer den Song hinzugefügt hat (UID, Name) und Stelle in der Reihenfolge */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val addedBy: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val addedByName: String = "",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val pos: Double = 0.0,
)

@Serializable
data class Member(val uid: String = "", val name: String = "")

@Serializable
data class Shared(
    val owner: String = "",
    /** Alle Mitglieder (der Besitzer zuerst) */
    val members: List<Member> = emptyList(),
    /** Eingeladen, noch nicht angenommen */
    val invited: List<Member> = emptyList(),
    /** [MODE_ADD] oder [MODE_EDIT] */
    val mode: String = MODE_ADD,
    /** Zähler der Song-Änderungen in der Cloud (neu laden, wenn er sich ändert) */
    val rev: Long = 0,
) {
    fun isOwner(me: String) = me.isNotEmpty() && owner == me

    /** Entfernen und Reihenfolge ändern */
    fun canEdit(me: String) = isOwner(me) || (mode == MODE_EDIT && members.any { it.uid == me })

    /** Einen bestimmten Eintrag entfernen (eigene Songs immer) */
    fun canRemove(me: String, item: Item) = canEdit(me) || (me.isNotEmpty() && item.addedBy == me)

    fun nameOf(uid: String) = (members + invited).firstOrNull { it.uid == uid }?.name ?: "Jemand"

    companion object {
        /** Mitglieder dürfen nur Songs hinzufügen (und eigene wieder entfernen) */
        const val MODE_ADD = "add"

        /** Mitglieder dürfen alles bearbeiten: hinzufügen, entfernen, Reihenfolge */
        const val MODE_EDIT = "edit"
    }
}

/** Vorgemerkte Änderung an einer gemeinsamen Playlist (für die Cloud) */
@Serializable
sealed interface SharedOp {
    val playlist: String

    @Serializable @SerialName("add")
    data class Add(override val playlist: String, val item: Item) : SharedOp

    @Serializable @SerialName("pos")
    data class Pos(override val playlist: String, val item: String, val pos: Double) : SharedOp

    @Serializable @SerialName("remove")
    data class Remove(override val playlist: String, val item: String) : SharedOp

    @Serializable @SerialName("rename")
    data class Rename(override val playlist: String, val name: String) : SharedOp
}

/** Datei `playlists.json` */
@Serializable
data class PlaylistFile(val version: Int = 1, val playlists: List<Playlist> = emptyList())

/** Was noch hochgeladen werden muss (`playlists-pending.json`, nur auf diesem Gerät) */
@Serializable
data class Pending(
    /** Gelöschte Playlists: ID → Zeitpunkt */
    val deleted: Map<String, Long> = emptyMap(),
    val ops: List<SharedOp> = emptyList(),
)
