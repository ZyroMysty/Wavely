package app.wavely.android.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Bequemer Zugriff auf tief verschachtelte Antworten: json.at("a", "b", 0, "c")

fun JsonElement?.at(vararg path: Any): JsonElement? {
    var current = this
    for (step in path) {
        current = when (step) {
            is String -> (current as? JsonObject)?.get(step)
            is Int -> (current as? JsonArray)?.getOrNull(step)
            else -> null
        } ?: return null
    }
    return current
}

fun JsonElement?.str(vararg path: Any): String? = (at(*path) as? JsonPrimitive)?.contentOrNull

fun JsonElement?.list(vararg path: Any): List<JsonElement> = (at(*path) as? JsonArray).orEmpty()

/** Erster Wert mit diesem Schlüssel, egal wie tief */
fun JsonElement?.find(key: String): JsonElement? = when (this) {
    is JsonObject -> this[key] ?: values.firstNotNullOfOrNull { it.find(key) }
    is JsonArray -> firstNotNullOfOrNull { it.find(key) }
    else -> null
}
