package app.wavely.android.core

import app.wavely.android.core.store.JsonFiles
import app.wavely.android.core.store.SettingsChange
import app.wavely.android.core.store.SettingsStore
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsTest {
    private val files = JsonFiles(Files.createTempDirectory("wavely").toFile())
    private fun file() = files.read<JsonObject>("settings.json")

    @Test
    fun keepsUnknownKeysAndWritesOnlyChanges() {
        files.file("settings.json").writeText("""{"discordRpc":true,"theme":"neon","autoplay":false}""")
        val store = SettingsStore(files)
        // Unbekannte Auswahl gilt als Standard, bleibt aber stehen
        assertEquals("dark", store.value.theme)
        assertFalse(store.value.autoplay)
        store.update { it.copy(accent = "#8b5cf6") }
        assertEquals(setOf("discordRpc", "theme", "autoplay", "accent"), file()!!.keys)
        assertEquals("neon", file().str("theme"))
        assertEquals("#8b5cf6", SettingsStore(files).value.accent)
    }

    @Test
    fun oneBadValueDoesNotLoseTheRest() {
        files.file("settings.json").writeText("""{"playbackRate":"schnell","accent":"#22c55e"}""")
        val s = SettingsStore(files).value
        assertEquals(1f, s.playbackRate)
        assertEquals("#22c55e", s.accent)
    }

    @Test
    fun brokenFileMeansDefaults() {
        files.file("settings.json").writeText("{kaputt")
        assertEquals("#ff4f7b", SettingsStore(files).value.accent)
    }

    @Test
    fun onlyLocalChangesAreReported() = runBlocking {
        val store = SettingsStore(files)
        val seen = mutableListOf<SettingsChange>()
        val job = launch(Dispatchers.Unconfined) { store.changes.collect(seen::add) }
        store.update { it.copy(autoplay = false, accent = "#3b82f6") }
        store.update { it }
        store.applyRemote(mapOf("theme" to JsonPrimitive("light")))
        job.cancel()
        assertEquals(listOf(setOf("autoplay", "accent")), seen.map { it.keys })
        assertEquals("light", store.value.theme)
        assertNull(store.rawValue("startView"))
    }
}
