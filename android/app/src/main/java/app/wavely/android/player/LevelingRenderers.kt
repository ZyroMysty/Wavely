package app.wavely.android.player

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import java.nio.ByteBuffer

/** Hängt den [Leveler] in die Tonausgabe von ExoPlayer und sagt ihm genau beim Übergang, welcher Song kommt */
@OptIn(UnstableApi::class)
class LevelingRenderers(context: Context, private val leveler: Leveler) : DefaultRenderersFactory(context) {
    private var renderer: SongRenderer? = null

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
        val sink = DefaultAudioSink.Builder(context).setEnableFloatOutput(false).setAudioProcessors(arrayOf(LevelingProcessor(leveler))).build()
        return object : ForwardingAudioSink(sink) {
            override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                renderer?.let { leveler.play(it.song(), it.songStart()) }
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
        }
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        out += SongRenderer(context, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink).also { renderer = it }
    }

    private class SongRenderer(
        context: Context,
        selector: MediaCodecSelector,
        fallback: Boolean,
        handler: Handler,
        listener: AudioRendererEventListener,
        sink: AudioSink,
    ) : MediaCodecAudioRenderer(context, selector, fallback, handler, listener, sink) {
        /** Beginn (Zeit des Renderers) → Song; der nächste wird schon gelesen, während der alte noch zu hören ist */
        private val songs = LinkedHashMap<Long, String?>()

        fun songStart() = outputStreamStartPositionUs
        fun song() = songs[songStart()]

        override fun onStreamChanged(formats: Array<out Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
            songs[startPositionUs] = timeline.song(mediaPeriodId)
            while (songs.size > 8) songs.remove(songs.keys.first())
            super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        }

        private fun Timeline.song(id: MediaSource.MediaPeriodId): String? {
            val index = getIndexOfPeriod(id.periodUid)
            if (index == C.INDEX_UNSET) return null
            return getWindow(getPeriod(index, Timeline.Period()).windowIndex, Timeline.Window()).mediaItem.mediaId
        }
    }
}

@OptIn(UnstableApi::class)
private class LevelingProcessor(private val leveler: Leveler) : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        // Immer eingeschaltet, sonst griffe der Schalter erst beim nächsten Song
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) = leveler.configure(inputAudioFormat.channelCount, inputAudioFormat.sampleRate)

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val output = replaceOutputBuffer(inputBuffer.remaining())
        leveler.process(inputBuffer, output)
        output.flip()
    }
}
