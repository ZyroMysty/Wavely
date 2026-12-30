package app.wavely.android.feature.lyrics

import android.util.LruCache
import app.wavely.android.AppGraph
import app.wavely.android.core.Feature
import app.wavely.android.core.PlayerPanel
import app.wavely.android.core.model.Track
import app.wavely.android.core.ui.Icons

/** Songtext zum laufenden Song als Reiter in der großen Player-Ansicht */
object LyricsFeature : Feature {
    override val playerPanel = PlayerPanel("Songtext", Icons.Lyrics) { LyricsPanel(it) }

    private lateinit var source: LyricsSource

    /** Schon geladene Texte, auch „gibt es nicht“ */
    private val known = LruCache<String, Result<Lyrics?>>(30)

    override fun start(graph: AppGraph) {
        source = LyricsSource(graph.http, { graph.youtube.lyrics(graph.matches.videoId(it)) })
    }

    fun cached(track: Track): Result<Lyrics?>? = known[track.key]

    suspend fun load(track: Track): Lyrics? = source.get(track).also { known.put(track.key, Result.success(it)) }
}
