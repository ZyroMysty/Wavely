package app.wavely.android.feature.sync

import app.wavely.android.account.Write
import app.wavely.android.core.at
import app.wavely.android.core.str
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/** Diese Einstellungen gelten auf allen Geräten (wie `SHARED` in `native/src/devices.rs`) */
val SHARED_SETTINGS = listOf(
    "theme", "accent", "startView", "autoplay", "syncYouTubeHistory", "playbackRate", "preservePitch", "normalize",
    "hideAiSongs", "smartShuffle", "detectDuplicates", "mergeDuplicates", "homeContinue", "homeMixes", "homeReleases",
    "homeAuto", "homeMoods", "friendsShare", "friendsInvisible", "modules", "listSort",
)

/** Gleicher Wert? Aus der Cloud kommt 1 statt 1.0 zurück. */
internal fun same(a: JsonElement?, b: JsonElement?): Boolean {
    fun number(v: JsonElement?) = (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    val (x, y) = number(a) to number(b)
    return if (x != null && y != null) abs(x - y) < 1e-6 else a == b
}

/** Stand der Einstellungen im Abgleich; je Schlüssel gewinnt die neueste Änderung */
@Serializable
data class SettingsSync(
    /** Werte nach dem letzten Abgleich */
    val known: Map<String, JsonElement> = emptyMap(),
    /** Letzte Änderung je Schlüssel (Unix-Millisekunden) */
    val changed: Map<String, Long> = emptyMap(),
    /** Hier geändert, aber noch nicht hochgeladen */
    val pending: Set<String> = emptySet(),
) {
    /** Seit dem letzten Abgleich hier Geändertes vormerken */
    fun note(local: Map<String, JsonElement>, now: Long): SettingsSync {
        val new = local.filter { (key, value) -> key in known && !same(known[key], value) }
        return if (new.isEmpty()) this else copy(known = known + new, changed = changed + new.mapValues { now }, pending = pending + new.keys)
    }

    /**
     * Stand der Cloud einarbeiten: neuer Stand und die Werte, die hier zu ändern sind. Beim ersten
     * Abgleich gewinnt die Cloud; was dort fehlt, wird zum Hochladen vorgemerkt.
     */
    fun merge(local: Map<String, JsonElement>, cloud: JsonObject?, now: Long): Pair<SettingsSync, Map<String, JsonElement>> {
        var next = this
        val apply = mutableMapOf<String, JsonElement>()
        for ((key, value) in local) {
            val remote = cloud.at("values", key).takeIf { it != null && it !is JsonNull }
            val at = cloud.str("changed", key)?.toDoubleOrNull()?.toLong() ?: 0
            if (remote == null) {
                next = next.copy(known = next.known + (key to value), changed = next.changed + (key to (next.changed[key] ?: now)), pending = next.pending + key)
            } else if (key !in known || at > (changed[key] ?: 0)) {
                next = next.copy(known = next.known + (key to remote), changed = next.changed + (key to at), pending = next.pending - key)
                if (!same(remote, value)) apply[key] = remote
            }
        }
        return next to apply
    }

    /** Nur die geänderten Schlüssel, nie das ganze Dokument */
    fun upload(path: String, device: String): Write {
        val keys = pending.filter { it in known }
        val data = buildJsonObject {
            put("device", device)
            put("values", JsonObject(keys.associateWith { known.getValue(it) }))
            put("changed", JsonObject(keys.associateWith { JsonPrimitive(changed[it] ?: 0) }))
        }
        return Write.merge(path, data, listOf("device") + keys.flatMap { listOf(Write.field("values", it), Write.field("changed", it)) }).serverTime("syncedAt")
    }

    /** [sent] ist oben; was sich inzwischen wieder geändert hat, bleibt vorgemerkt */
    fun uploaded(sent: SettingsSync) = copy(pending = pending.filterTo(mutableSetOf()) { it !in sent.pending || changed[it] != sent.changed[it] })
}
