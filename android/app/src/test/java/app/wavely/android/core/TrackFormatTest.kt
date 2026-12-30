package app.wavely.android.core

import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.player.Resume
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Das JSON muss zu `Track` in `native/src/player.rs` passen: beide Geräte lesen dieselben Dokumente */
class TrackFormatTest {
    private fun json(t: Track) = AppJson.encodeToJsonElement(Track.serializer(), t).jsonObject

    @Test
    fun emptyFieldsAreOmittedLikeOnThePc() {
        // Immer dabei (auch als null) bzw. nur mit Inhalt
        assertEquals(setOf("source", "id", "title", "artist", "album", "duration", "artworkUrl"), json(Track("youtube", "a", "T")).keys)
        val full = Track("soundcloud", "1", "T", "A", listOf(ArtistRef("UC1", "A")), "Al", "MPRE1", 12.5, "img", "url", "C:/x.mp3", true)
        assertEquals(setOf("source", "id", "title", "artist", "artists", "album", "albumId", "duration", "artworkUrl", "url", "path", "snipped"), json(full).keys)
        assertEquals(full, AppJson.decodeFromJsonElement(Track.serializer(), json(full)))
    }

    @Test
    fun readsOldAndUnknownData() {
        val t = AppJson.decodeFromString<Track>("""{"source":"soundcloud","id":12345,"title":"X","duration":200,"artist":null,"neu":{"a":1},"artists":[{"id":null,"name":"B"}]}""")
        assertEquals("soundcloud:12345", t.key)
        assertEquals(200.0, t.duration, 0.0)
        assertEquals(listOf(ArtistRef(null, "B")), t.artists)
    }

    @Test
    fun resumeFromThePc() {
        val r = AppJson.decodeFromString<Resume>("""{"queue":[{"source":"youtube","id":"a","title":"A"},{"source":"youtube","id":"b","title":"B"}],"index":7,"position":12.0,"shuffle":true,"repeat":"one"}""")
        val q = r.toQueue()
        assertEquals("b", q.current?.id)
        assertEquals("one", AppJson.encodeToJsonElement(Resume.serializer(), r).str("repeat"))
    }
}
