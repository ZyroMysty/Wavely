package app.wavely.android.core

import java.io.IOException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Test

class ProblemTest {
    @Test
    fun findsTheCause() {
        assertEquals(Cause.OFFLINE, Problem.classify(IOException("x", UnknownHostException("music.youtube.com"))))
        assertEquals(Cause.UNAVAILABLE, Problem.classify(RuntimeException(WavelyException(Cause.UNAVAILABLE, "weg"))))
        assertEquals(Cause.AGE_RESTRICTED, Problem.classify("Sign in to confirm your age"))
        assertEquals(Cause.REFUSED, Problem.classify("Sign in to confirm you're not a bot"))
        assertEquals(Cause.REFUSED, Problem.classify("HTTP 403"))
        assertEquals(Cause.LOGIN_EXPIRED, Problem.classify("HTTP 401"))
        assertEquals(Cause.SERVICE_DOWN, Problem.classify("HTTP 503"))
        // Zahlen in Adressen oder längeren Zahlen sagen nichts
        assertEquals(Cause.OTHER, Problem.classify("seltsam https://x.de/404?a=403 id 14035"))
    }
}
