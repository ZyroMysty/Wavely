package app.wavely.android.youtube

import app.wavely.android.core.Cause
import app.wavely.android.core.Problem
import app.wavely.android.core.WavelyException
import app.wavely.android.core.store.AppJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class YtPlayerTest {
    private fun json(text: String) = AppJson.parseToJsonElement(text) as JsonObject

    private fun cause(status: String) = Problem.classify(assertThrows(WavelyException::class.java) { YtPlayer.check(json("""{"playabilityStatus":$status}""")) })

    @Test
    fun explainsWhyASongIsLocked() {
        YtPlayer.check(json("""{"playabilityStatus":{"status":"OK"}}"""))
        assertEquals(Cause.AGE_UNVERIFIED, cause("""{"status":"LOGIN_REQUIRED","reason":"Bestätige dein Alter"}"""))
        assertEquals(Cause.AGE_UNVERIFIED, cause("""{"status":"AGE_VERIFICATION_REQUIRED"}"""))
        assertEquals(Cause.REFUSED, cause("""{"status":"LOGIN_REQUIRED","reason":"Melde dich an, damit wir sehen, dass du kein Bot bist"}"""))
        assertEquals(Cause.UNAVAILABLE, cause("""{"status":"UNPLAYABLE","reason":"In deinem Land gesperrt, Message"}"""))
    }

    @Test
    fun readsLockedAddresses() {
        val format = json("""{"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","averageBitrate":255000,"signatureCipher":"s=ab%3Dc&sp=sig&url=https%3A%2F%2Fa.example%2Fx%3Fn%3D1%26clen%3D5"}""")
        assertEquals(LockedUrl("https://a.example/x?n=1&clen=5", "ab=c", "sig"), YtPlayer.locked(format))
        val stream = YtPlayer.stream(format, "https://fertig")
        assertEquals("audio/mp4" to 255, stream.mime to stream.bitrate)
        assertEquals(LockedUrl("https://b"), YtPlayer.locked(json("""{"url":"https://b"}""")))
    }

    @Test
    fun choosesQuality() {
        val list = listOf(YtStream("a", "audio/mp4", 129, 0), YtStream("b", "audio/webm", 128, 0), YtStream("c", "audio/webm", 48, 0), YtStream("d", "audio/webm", 63, 0))
        assertEquals("b", YtStreams.choose(list, "high")?.url)
        assertEquals("d", YtStreams.choose(list, "low")?.url)
        assertEquals("a", YtStreams.choose(list.take(1), "low")?.url)
    }

    @Test
    fun reportsLikeTheWebsite() {
        val r = YtPlayer.reportRequest("https://s.youtube.com/api/stats/playback?docid=x&ver=1", YtCookies("a=1; SAPISID=geheim", "2"), "CPN")
        assertEquals("https://s.youtube.com/api/stats/playback?docid=x&ver=2&c=WEB_REMIX&cpn=CPN", r.url.toString())
        assertEquals("2", r.header("X-Goog-AuthUser"))
        assertTrue(r.header("Authorization")!!.startsWith("SAPISIDHASH ") && "geheim" !in r.header("Authorization")!!)
        assertEquals(16, YtPlayer.cpn().length)
    }

    @Test
    fun preparesThePlayerScript() {
        val script = """var _yt_player={};(function(g){x={signatureTimestamp:20802};pa=function(a,h){var l=new g.ur(h.url,!0);if(h.s){var m=l;m.set(h.sp,Zk(h.s))}return l}})(_yt_player);"""
        val p = PlayerScript.prepare(script)
        assertEquals(20802, p.timestamp)
        assertTrue("function build(h){var l=new g.ur(h.url,!0);if(h.s){var m=l;m.set(h.sp,Zk(h.s))}return l}" in p.code)
        assertTrue(p.code.endsWith("})(_yt_player);"))
        assertThrows(WavelyException::class.java) { PlayerScript.prepare("(function(g){})(_yt_player);") }
    }

    @Test
    fun accountStreamsAreKeptApart() = runBlocking {
        var quality = "premium"
        var fetched = 0
        val account = object : AccountStreams {
            override val loggedIn = true
            override suspend fun premium(id: String) = YtStream("https://p${++fetched}", "audio/mp4", 256, System.nanoTime(), "premium", true)
            override suspend fun ageRestricted(id: String, quality: String) = error("nicht nötig")
        }
        val streams = YtStreams(OkHttpClient(), account) { quality }
        assertEquals("https://p1", streams.get("x").url)
        assertEquals("https://p1", streams.get("x").url)
        // Mitten im Song bleibt es bei derselben Datei
        quality = "high"
        assertEquals("https://p1", streams.get("x", start = false).url)
        assertNotNull(streams)
    }
}
