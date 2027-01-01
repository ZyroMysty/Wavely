package app.wavely.android.youtube

import app.wavely.android.core.store.AppJson
import app.wavely.android.core.list
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.str
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Umordnen einer eigenen Playlist; statt YouTube antwortet ein Nachbau mit Seiten zu je drei Songs */
class YtPlaylistOrderTest {
    /** Video und Kennung des Eintrags; „b“ steht zweimal drin, „x“ und „y“ sind ausgegraut */
    private var server = listOf("a", "x", "b", "c", "b", "d", "e", "y").mapIndexed { i, v -> YtParser.Entry(v, "S$i") }
    private var refuse = false

    private fun row(e: YtParser.Entry): String {
        val grey = if (e.video in "xy") """"musicItemRendererDisplayPolicy":"MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT",""" else ""
        return """{"musicResponsiveListItemRenderer":{$grey"playlistItemData":{"videoId":"${e.video}","playlistSetVideoId":"${e.id}"},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"${e.video}"}]}}}]}}"""
    }

    private fun page(at: Int): String {
        val rows = server.drop(at).take(3).map(::row)
        val more = """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"${at + 3}"}}}}"""
        return (if (at + 3 < server.size) rows + more else rows).joinToString(",", "[", "]")
    }

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val sent = Buffer().also { request.body?.writeTo(it) }.readUtf8()
        val answer = when {
            "results" in request.url.encodedPath -> """"USER_SESSION_ID":"1" "datasyncId":"1||" "SESSION_INDEX":"0""""
            "edit_playlist" in request.url.encodedPath -> {
                val action = AppJson.parseToJsonElement(sent).list("actions").single()
                if (!refuse) {
                    assertEquals("ACTION_MOVE_VIDEO_BEFORE", action.str("action"))
                    val moved = server.single { it.id == action.str("setVideoId") }
                    val rest = server - moved
                    val before = action.str("movedSetVideoIdSuccessor")?.let { id -> rest.indexOfFirst { it.id == id }.also { assertTrue(it >= 0) } } ?: rest.size
                    server = rest.take(before) + moved + rest.drop(before)
                }
                """{"status":"${if (refuse) "STATUS_FAILED" else "STATUS_SUCCEEDED"}"}"""
            }
            else -> {
                val next = AppJson.parseToJsonElement(sent).str("continuation")
                if (next != null) {
                    """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":${page(next.toInt())}}}]}"""
                } else {
                    val header = if (request.header("Authorization") != null) "musicEditablePlaylistDetailHeaderRenderer" else "anderes"
                    """{"contents":{"twoColumnBrowseResultsRenderer":{
                        "tabs":[{"$header":{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Meine"}]}}}}}],
                        "secondaryContents":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":${page(0)}}}]}}}}}"""
                }
            }
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(answer.toResponseBody()).build()
    }.build()
    private val login = YtLogin(JsonFiles(Files.createTempDirectory("wavely").toFile()), http) { null }
    private val music = YtMusic(InnerTube(http) { login.cookies }, login)

    private suspend fun shown() = music.collection("playlist", "PL1").tracks.map { it.id }

    @Test
    fun everyMoveEndsUpAsShown() = runBlocking {
        login.accept("SAPISID=erfunden")
        val original = server
        val before = shown()
        assertEquals(listOf("a", "b", "c", "b", "d", "e"), before)
        for (from in before.indices) for (to in before.indices) {
            if (from == to) continue
            server = original
            music.moveInPlaylist("PL1", before, from, to)
            val expected = before.toMutableList().apply { add(to, removeAt(from)) }
            assertEquals("$from → $to", expected, shown())
            assertEquals(original.toSet(), server.toSet())
        }
    }

    @Test
    fun quickMovesRunOneAfterAnother() = runBlocking {
        login.accept("SAPISID=erfunden")
        var order = shown()
        val moves = listOf(0 to 5, 5 to 2, 1 to 0, 3 to 5).map { (from, to) ->
            val old = order
            order = old.toMutableList().apply { add(to, removeAt(from)) }
            async { music.moveInPlaylist("PL1", old, from, to) }
        }
        moves.awaitAll()
        assertEquals(order, shown())
    }

    @Test
    fun onlyOwnPlaylistsAndOnlyIfYouTubeAgrees() = runBlocking {
        assertEquals(false, music.collection("playlist", "PL1").info.editable)
        login.accept("SAPISID=erfunden")
        assertEquals(true, music.collection("playlist", "PL1").info.editable)
        refuse = true
        assertTrue(runCatching { music.moveInPlaylist("PL1", shown(), 0, 1) }.isFailure)
        // Song inzwischen woanders gelöscht
        assertTrue(runCatching { music.moveInPlaylist("PL1", listOf("weg", "a"), 0, 1) }.isFailure)
        assertNull(YtParser.moveTarget(server.take(3), listOf("a", "b", "c"), 0, 1))
    }
}
