package app.wavely.android.core.store

import java.io.File
import java.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

/** Einheitliche JSON-Einstellungen: unbekannte Felder (neuere Version, anderes Gerät) stören nicht */
@OptIn(ExperimentalSerializationApi::class)
val AppJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = true
}

/**
 * Lokale Daten als JSON-Dateien im privaten App-Ordner, wie `Store` in `native/src/store.rs`
 * (gleiche Dateinamen und Formate). Jede Funktion benutzt ihre eigene Datei. Nicht im UI-Thread
 * aufrufen, wenn die Datei groß werden kann.
 */
class JsonFiles(private val dir: File) {
    init {
        dir.mkdirs()
    }

    fun file(name: String) = File(dir, name)

    inline fun <reified T> read(name: String): T? = read(name, AppJson.serializersModule.serializer<T>())

    inline fun <reified T> write(name: String, value: T) = write(name, AppJson.serializersModule.serializer<T>(), value)

    /** `null`, wenn es die Datei nicht gibt oder sie kaputt ist */
    @Synchronized
    fun <T> read(name: String, serializer: KSerializer<T>): T? =
        runCatching { AppJson.decodeFromString(serializer, file(name).readText()) }.getOrNull()

    /** Erst in eine Zwischendatei schreiben, damit bei einem Absturz nichts kaputtgeht */
    @Synchronized
    fun <T> write(name: String, serializer: KSerializer<T>, value: T) {
        val target = file(name)
        val tmp = File(target.path + ".tmp")
        try {
            target.parentFile?.mkdirs()
            tmp.writeText(AppJson.encodeToString(serializer, value))
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (_: IOException) {
            // Speicher voll o. Ä.: der alte Stand bleibt
        }
    }

    @Synchronized
    fun delete(name: String) {
        file(name).delete()
    }
}
