package app.wavely.android.core.store

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Einstellungen mit denselben Schlüsseln und Standardwerten wie `Settings` in
 * `native/src/store.rs`. Nur was am Handy Sinn ergibt; reine Windows-Schlüssel (Fenster, Discord …)
 * bleiben unangetastet in der Datei, falls sie dort stehen.
 */
@Serializable
data class Settings(
    /** "system" | "dark" | "light" */
    val theme: String = "dark",
    val accent: String = "#ff4f7b",
    val startView: String = "home",
    val autoplay: Boolean = true,
    val syncYouTubeHistory: Boolean = true,
    val playbackRate: Float = 1f,
    /** Beim Tempo die Tonhöhe beibehalten */
    val preservePitch: Boolean = true,
    val normalize: Boolean = false,
    val hideAiSongs: Boolean = false,
    /** Zufall mit Künstler-Abstand, kürzlich Gehörtes ans Ende, Likes etwas öfter vorne */
    val smartShuffle: Boolean = true,
    val detectDuplicates: Boolean = true,
    val mergeDuplicates: Boolean = false,
    val homeContinue: Boolean = true,
    val homeMixes: Boolean = true,
    val homeReleases: Boolean = true,
    val homeAuto: Boolean = true,
    val homeMoods: List<String> = listOf("fokus", "sport", "chill", "party", "schlaf"),
    val friendsShare: Boolean = true,
    val friendsInvisible: Boolean = false,
    /** Dienste an/aus (fehlt = an) */
    val modules: Map<String, Boolean> = emptyMap(),
    /** Sortierung je Liste („wavely:<id>“, „youtube:<id>“ …) → „title-asc“ usw. */
    val listSort: Map<String, String> = emptyMap(),
    // Ab hier: gilt nur für dieses Gerät (siehe docs/geraete-abgleich.md)
    /** "low" | "high" | "premium" */
    val streamQuality: String = "high",
    /** Dasselbe für mobile Daten; gibt es nur am Handy */
    val streamQualityMobile: String = "high",
    val downloadQuality: String = "high",
    /** Offline-Songs nur im WLAN laden (gibt es am PC nicht) */
    val downloadWifiOnly: Boolean = true,
    val errorReports: Boolean = true,
)

/** Welche Schlüssel sich hier am Gerät geändert haben (Unix-Millisekunden) – für den Abgleich */
data class SettingsChange(val keys: Set<String>, val at: Long)

class SettingsStore(private val files: JsonFiles) {
    /** Vollständiger Inhalt der Datei, auch unbekannte Schlüssel und Werte */
    private var raw: JsonObject = files.read<JsonObject>(FILE) ?: JsonObject(emptyMap())
    private val _state = MutableStateFlow(parse(raw))
    val state: StateFlow<Settings> = _state.asStateFlow()
    val value: Settings get() = _state.value

    private val _changes = MutableSharedFlow<SettingsChange>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Änderungen durch die Nutzerin (nicht die aus [applyRemote]) */
    val changes: SharedFlow<SettingsChange> = _changes.asSharedFlow()

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val before = AppJson.encodeToJsonElement(value) as JsonObject
        val next = change(value)
        val after = AppJson.encodeToJsonElement(next) as JsonObject
        // Nur wirklich geänderte Schlüssel anfassen: ein hier unbekannter Wert bleibt so stehen
        val changed = after.filter { (key, v) -> before[key] != v }
        if (changed.isEmpty()) return
        store(JsonObject(raw + changed))
        _changes.tryEmit(SettingsChange(changed.keys, System.currentTimeMillis()))
    }

    /** Werte von einem anderen Gerät übernehmen (löst kein [changes] aus) */
    @Synchronized
    fun applyRemote(values: Map<String, JsonElement>) = store(JsonObject(raw + values))

    /** Gespeicherter Wert, wie er in der Datei steht (`null` = Standard) */
    @Synchronized
    fun rawValue(key: String): JsonElement? = raw[key]

    private fun store(next: JsonObject) {
        raw = next
        files.write(FILE, next)
        _state.value = parse(next)
    }

    companion object {
        private const val FILE = "settings.json"

        /** Ein unbrauchbarer Wert (falscher Typ, unbekannte Auswahl) zählt als Standard, der Rest gilt trotzdem */
        fun parse(raw: JsonObject): Settings {
            val usable = raw.filter { (key, value) ->
                allowed[key]?.let { (value as? JsonPrimitive)?.content in it } ?: true
            }
            runCatching { AppJson.decodeFromJsonElement<Settings>(JsonObject(usable)) }.onSuccess { return it }
            val good = usable.filter { (key, value) ->
                runCatching { AppJson.decodeFromJsonElement<Settings>(JsonObject(mapOf(key to value))) }.isSuccess
            }
            return AppJson.decodeFromJsonElement(JsonObject(good))
        }

        private val allowed = mapOf(
            "theme" to setOf("system", "dark", "light"),
            "streamQuality" to setOf("low", "high", "premium"),
            "streamQualityMobile" to setOf("low", "high", "premium"),
            "downloadQuality" to setOf("low", "high", "premium"),
        )
    }
}
