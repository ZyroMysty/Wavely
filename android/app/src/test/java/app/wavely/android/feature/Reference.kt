package app.wavely.android.feature

import app.wavely.android.core.at
import app.wavely.android.core.list
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.Play
import app.wavely.android.core.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Vergleichswerte aus dem Windows-Code (`src/test/reference`, dort steht, wie sie neu erzeugt werden) */
object Reference {
    val json: JsonElement by lazy {
        AppJson.parseToJsonElement(javaClass.getResourceAsStream("/reference.json")!!.bufferedReader().readText())
    }
    val now by lazy { json.long("now") }
    val plays by lazy { json.list("plays").map { Play.parse(it as JsonObject) } }
}

fun JsonElement?.long(vararg path: Any): Long = str(*path)!!.toLong()
fun JsonElement?.strings(vararg path: Any): List<String> = list(*path).map { it.str()!! }
fun JsonElement?.isNull(vararg path: Any) = at(*path).str() == null
