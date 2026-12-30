package app.wavely.android.youtube

import app.wavely.android.core.store.JsonFiles
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nur mit erfundenen Cookies; statt YouTube antwortet ein Platzhalter */
class YtLoginTest {
    private val page = """"USER_SESSION_ID":"1" "datasyncId":"123||456" "SESSION_INDEX":"2""""
    private var html = page
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(html.toResponseBody()).build()
    }.build()
    private val files = JsonFiles(Files.createTempDirectory("wavely").toFile())
    private var renewals = 0
    private var fresh: String? = "SAPISID=neu"
    private fun login() = YtLogin(files, http) { renewals++; fresh }

    @Test
    fun readsTheAccount() {
        assertEquals(YtCookies("c", "2", "123"), YtLogin.parseSession("c", page))
        assertNull(YtLogin.parseSession("c", """"USER_SESSION_ID":"1" "datasyncId":"456||"""").pageId)
        assertThrows(LoginExpiredException::class.java) { YtLogin.parseSession("c", "<html>") }
        assertTrue(YtLogin.hasLogin("a=1; SAPISID=x"))
        assertFalse(YtLogin.hasLogin("a=1; __Secure-3PAPISID=x"))
    }

    @Test
    fun authorizationHeader() {
        // sha1("1700000000 abc/def https://music.youtube.com")
        val sha = java.security.MessageDigest.getInstance("SHA-1").digest("1700000000 abc/def https://music.youtube.com".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals("SAPISIDHASH 1700000000_$sha", YtCookies("x=1; SAPISID=abc/def; y=2").authorization("https://music.youtube.com", 1_700_000_000))
        assertNull(YtCookies("x=1").authorization("https://music.youtube.com"))
    }

    @Test
    fun expiredLoginIsRenewedOnce() = runBlocking {
        val login = login()
        login.accept("SAPISID=alt")
        val results = (1..3).map {
            async { login.withLogin { if (login.cookies!!.cookie == "SAPISID=alt") { kotlinx.coroutines.yield(); throw LoginExpiredException() } else "ok" } }
        }.awaitAll()
        assertEquals(listOf("ok", "ok", "ok"), results)
        assertEquals(1, renewals)
        assertEquals("SAPISID=neu", login().cookies?.cookie)
    }

    @Test
    fun showsWhenRenewingFails() = runBlocking {
        val login = login()
        login.accept("SAPISID=alt")
        fresh = null
        assertTrue(runCatching { login.withLogin<Unit> { throw LoginExpiredException() } }.exceptionOrNull() is LoginExpiredException)
        assertEquals(YtLoginState.EXPIRED, login.state.value)
        login.logout()
        assertEquals(YtLoginState.LOGGED_OUT, login.state.value)
        assertNull(login().cookies)
    }
}
