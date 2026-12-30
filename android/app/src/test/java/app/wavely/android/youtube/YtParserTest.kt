package app.wavely.android.youtube

import app.wavely.android.core.model.ArtistRef
import app.wavely.android.core.store.AppJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YtParserTest {
    private fun json(s: String) = AppJson.parseToJsonElement(s)
    private fun browse(id: String, type: String) =
        """"navigationEndpoint":{"browseEndpoint":{"browseId":"$id","browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_$type"}}}}"""
    private fun column(runs: String) = """{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[$runs]}}}"""

    private fun song(extra: String = "") = json(
        """{"musicResponsiveListItemRenderer":{$extra"playlistItemData":{"videoId":"v1","playlistSetVideoId":"set1"},
        "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"klein","width":60},{"url":"gross","width":120}]}}},
        "flexColumns":[${column("""{"text":"Titel"}""")},
        ${column("""{"text":"Song"},{"text":" • "},{"text":"A",${browse("UCa", "ARTIST")}},{"text":" & "},{"text":"B",${browse("UCb", "ARTIST")}},{"text":" • "},{"text":"Platte",${browse("MPRE1", "ALBUM")}},{"text":" • "},{"text":"3:32"}""")},
        ${column("""{"text":"12 Mio. Wiedergaben"}""")}]}}""",
    )

    @Test
    fun readsASong() {
        val t = (YtParser.item(song()) as YtItem.Song).track
        assertEquals("Titel", t.title)
        assertEquals(listOf(ArtistRef("UCa", "A"), ArtistRef("UCb", "B")), t.artists)
        assertEquals("A, B", t.artist)
        assertEquals("Platte" to "MPRE1", t.album to t.albumId)
        assertEquals(212.0, t.duration, 0.0)
        assertEquals("gross", t.artworkUrl)
        assertEquals("https://music.youtube.com/watch?v=v1", t.url)
    }

    @Test
    fun skipsWhatIsGone() {
        assertNull(YtParser.item(song(""""musicItemRendererDisplayPolicy":"MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT",""")))
        assertNull(YtParser.item(json("""{"neuesDing":{}}""")))
    }

    @Test
    fun seconds() {
        assertEquals(212.0, YtParser.seconds("3:32")!!, 0.0)
        assertEquals(3723.0, YtParser.seconds("1:02:03")!!, 0.0)
        listOf(null, "", "2020", "a:b", ":3", "1:2:3:4").forEach { assertNull(it, YtParser.seconds(it)) }
    }

    @Test
    fun loginAndEntryId() {
        fun answer(v: String) = json("""{"responseContext":{"serviceTrackingParams":[{"params":[{"key":"x","value":"0"},{"key":"logged_in","value":"$v"}]}]}}""")
        assertTrue(YtParser.signedOut(answer("0")))
        assertFalse(YtParser.signedOut(answer("1")))
        assertFalse(YtParser.signedOut(json("{}")))
        assertEquals("set1", YtParser.entryId(json("""{"a":[1,{"b":${song()}}]}"""), "v1"))
        assertNull(YtParser.entryId(song(), "v2"))
    }
}
