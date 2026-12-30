package app.wavely.android.core.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive

/**
 * Song aus einer beliebigen Quelle. Gleiches JSON wie `Track` in `native/src/player.rs` – Playlists,
 * Verlauf und „Weiterhören“ wandern zwischen den Geräten. Felder, die der PC bei leerem Wert
 * weglässt, fehlen auch hier ([EncodeDefault.Mode.NEVER]).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Track(
    /** "youtube" | "local" | "soundcloud" | "spotify" */
    val source: String = "",
    @Serializable(StringOrNumber::class) val id: String = "",
    val title: String = "",
    val artist: String? = null,
    /** Einzelne Künstler mit Kanal-ID (anklickbar) */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val artists: List<ArtistRef> = emptyList(),
    val album: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val albumId: String? = null,
    /** Sekunden, 0 = unbekannt */
    val duration: Double = 0.0,
    val artworkUrl: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val url: String? = null,
    /** Lokale Datei */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val path: String? = null,
    /** SoundCloud: nur 30-Sekunden-Ausschnitt */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val snipped: Boolean = false,
) {
    /** „quelle:id“ – eindeutiger Schlüssel wie am PC */
    val key: String get() = "$source:$id"

    fun sameAs(other: Track) = source == other.source && id == other.id

    companion object {
        const val YOUTUBE = "youtube"
        const val LOCAL = "local"
        const val SOUNDCLOUD = "soundcloud"
        const val SPOTIFY = "spotify"
    }
}

@Serializable
data class ArtistRef(val id: String? = null, val name: String = "")

/** SoundCloud-IDs sind in alten Daten Zahlen */
object StringOrNumber : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("StringOrNumber", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(value)
    override fun deserialize(decoder: Decoder): String =
        ((decoder as? JsonDecoder)?.decodeJsonElement() as? JsonPrimitive)?.content ?: ""
}
