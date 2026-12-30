package app.wavely.android.core

import app.wavely.android.core.model.Track
import app.wavely.android.core.store.AppJson
import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.Play
import app.wavely.android.core.store.PlayLog
import app.wavely.android.core.store.fnvHash
import app.wavely.android.feature.Reference
import app.wavely.android.feature.recap.PlayRecorder
import app.wavely.android.feature.strings
import app.wavely.android.player.PlayerEvent
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlayLogTest {
    private val files = JsonFiles(Files.createTempDirectory("wavely").toFile())
    private val log = PlayLog(files)
    private val lines get() = files.file("stats/plays.jsonl").readText()

    @Test
    fun idsAndFormatLikeOnThePc() {
        for ((text, hash) in Reference.json.at("hashes")!!.jsonObject) assertEquals(hash.str(), fnvHash(text))
        assertEquals(Reference.json.strings("playKeys"), Reference.plays.take(30).map { it.playKey })
        for (raw in Reference.json.list("plays")) assertEquals(raw, Play.parse(raw as JsonObject).toJson())

        val track = Track("youtube", "a", "Titel", "A, B", album = "Al", duration = 187.6, artworkUrl = "bild")
        log.add(Play.of(track, 1000, 42.5)!!)
        assertEquals(
            AppJson.parseToJsonElement("""{"t":1000,"s":43,"d":188,"src":"youtube","id":"a","title":"Titel","artist":"A, B","album":"Al","art":"bild"}"""),
            AppJson.parseToJsonElement(lines),
        )
        assertNull("unter 10 Sekunden", Play.of(track, 1000, 9.9))
    }

    @Test
    fun nothingTwiceAndBrokenLinesAreSkipped() {
        val a = Play(5, 20, "youtube", "a", "A")
        val b = Play(9, 20, "youtube", "b", "B")
        assertEquals(listOf(a, b), log.append(listOf(b, a, a)))
        assertEquals(1, log.version.value)
        assertEquals(emptyList<Play>(), log.append(listOf(a)))
        // Abgebrochenes Schreiben: Rest einer Zeile ohne Zeilenende
        files.file("stats/plays.jsonl").appendText("""{"t":10,"s":""")
        val c = Play(11, 20, "youtube", "c", "C")
        log.add(c)
        assertEquals(listOf(a, b, c), PlayLog(files).load())
        assertEquals(listOf(b, c), log.load(since = 9))
    }

    @Test
    fun songIsRecordedWhenFinishedOrAfterACrash() = runTest {
        val track = Track("youtube", "a", "A", duration = 200.0)
        fun recorder() = PlayRecorder(files, log, TestScope(testScheduler), StandardTestDispatcher(testScheduler))
        val first = recorder()
        first.handle(PlayerEvent.Started(track, 100))
        first.handle(PlayerEvent.Progress(track, 100, 25.0, 200.0, 25.0))
        assertEquals(25L, first.current?.s)
        first.handle(PlayerEvent.Finished(track, 100, 30.0))
        first.handle(PlayerEvent.Started(track.copy(id = "b"), 200))
        assertNull(first.current)
        first.handle(PlayerEvent.Progress(track.copy(id = "b"), 200, 15.0, 200.0, 15.0))
        advanceUntilIdle()
        assertEquals(listOf(30L), log.load().map { it.s })
        // App beendet, ohne dass der Song abgeschlossen wurde
        recorder().recover()
        advanceUntilIdle()
        recorder().recover()
        advanceUntilIdle()
        assertEquals(listOf("a" to 30L, "b" to 15L), log.load().map { it.id to it.s })
    }
}
