package app.wavely.android.core

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ErrorLogTest {
    private val sent = mutableListOf<ErrorReport>()

    @Before
    fun start() {
        ErrorLog.reset()
        ErrorLog.send = { sent += it }
    }

    @After
    fun stop() {
        ErrorLog.send = null
        ErrorLog.reset()
    }

    @Test
    fun nothingPersonalInside() {
        val text = ErrorLog.clean(
            "Laden von https://rr3---sn-x.googlevideo.com/videoplayback?ip=1.2.3.4&id=x für mia.muster@web.de: " +
                "/storage/emulated/0/Music/Mein Lied.mp3: open failed, content://media/external/audio/7, Playlist „Für Lea“ fehlt",
        )
        for (secret in listOf("1.2.3.4", "mia", "Mein Lied", "media/external", "Lea")) assertFalse(text, secret in text)
        assertTrue(text, "https://googlevideo.com/videoplayback" in text)
        assertTrue(text, "open failed" in text)
        assertFalse("Lea" in ErrorLog.clean("Unexpected token\nJSON input: {\"name\":\"Lea\"}"))
    }

    @Test
    fun eachOnceAndNotTooMany() {
        repeat(3) { ErrorLog.report("meldung", "Speichern", IllegalStateException("kaputt")) }
        assertEquals(1, sent.size)
        assertTrue(sent[0].message, sent[0].message.startsWith("[sonstiges] Speichern: IllegalStateException: kaputt"))
        repeat(50) { ErrorLog.report("meldung", "Nr $it", IllegalStateException("kaputt")) }
        assertEquals(ErrorLog.MAX_PER_RUN, sent.size)
    }

    @Test
    fun hintsAreNotErrors() {
        for (c in listOf(Cause.OFFLINE, Cause.AGE_RESTRICTED, Cause.LOGIN_EXPIRED)) ErrorLog.report("seite", "Laden", WavelyException(c, "x"))
        assertEquals(0, sent.size)
    }

    @Test
    fun crashIsReportedOnceNextTime() {
        val dir = Files.createTempDirectory("wavely").toFile()
        File(dir, "crash.txt").writeText(ErrorLog.crashText(IllegalStateException("bei a@b.de"), "1.2"))
        ErrorLog.reportCrash(dir)
        ErrorLog.reportCrash(dir)
        assertEquals("absturz", sent.single().area)
        assertTrue(sent[0].message, "ErrorLogTest" in sent[0].message && "[Wavely 1.2]" in sent[0].message)
        assertFalse("a@b.de" in sent[0].message)
        assertFalse(File(dir, "crash.txt").exists())
    }
}
