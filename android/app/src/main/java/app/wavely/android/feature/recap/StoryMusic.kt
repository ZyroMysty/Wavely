package app.wavely.android.feature.recap

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import app.wavely.android.AppGraph
import app.wavely.android.core.model.Track
import app.wavely.android.player.TrackDataSource
import app.wavely.android.player.trackUri
import kotlin.math.floor

/**
 * Leise Hintergrundmusik der Story aus den eigenen Top-Songs. Ein eigener kleiner Player: So bleiben
 * Warteschlange, Verlauf, Statistik und Punkte unberührt, und danach geht es weiter, wo es war.
 */
@OptIn(UnstableApi::class)
class StoryMusic private constructor(private val graph: AppGraph, private val tracks: List<Track>) {
    private val wasPlaying = graph.player.state.value.playing
    private val exo = ExoPlayer.Builder(graph.app)
        .setMediaSourceFactory(ProgressiveMediaSource.Factory(TrackDataSource.Factory(graph.http, graph::audioSource) as DataSource.Factory))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build()

    init {
        if (wasPlaying) graph.player.pause()
        exo.volume = LEVEL
        exo.repeatMode = Player.REPEAT_MODE_ALL
        exo.setMediaItems(tracks.map { MediaItem.fromUri(trackUri(it)) })
        song(0)
    }

    /** Ab einer schönen Stelle, nicht ganz vom Anfang */
    fun song(index: Int) {
        if (index !in tracks.indices) return
        val duration = tracks[index].duration
        exo.seekTo(index, if (duration > 90) floor((duration * 0.3).coerceAtMost(60.0)).toLong() * 1000 else 0)
        exo.prepare()
        exo.play()
    }

    fun mute(on: Boolean) {
        exo.volume = if (on) 0f else LEVEL
    }

    fun running(on: Boolean) = if (on) exo.play() else exo.pause()

    fun release() {
        exo.release()
        if (wasPlaying) graph.player.play()
    }

    companion object {
        private const val LEVEL = 0.6f

        /** `null`, wenn gemeinsam gehört wird: Dann läuft weiter, was im Raum läuft */
        fun start(graph: AppGraph, tracks: List<Track>): StoryMusic? =
            if (tracks.isEmpty() || graph.player.interceptor != null || graph.player.followsOther) null else StoryMusic(graph, tracks)
    }
}
