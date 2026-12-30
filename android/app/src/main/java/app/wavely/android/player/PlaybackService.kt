package app.wavely.android.player

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import app.wavely.android.MainActivity
import app.wavely.android.R
import app.wavely.android.feature.offline.CoverBitmaps
import app.wavely.android.graph
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Hält die Wiedergabe im Hintergrund am Leben und zeigt Benachrichtigung und Sperrbildschirm.
 * Der Player selbst gehört dem [PlayerController], nicht dem Dienst.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val controller = graph.player
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_PLAYER, true).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, SessionPlayer(controller)).setSessionActivity(open).setCallback(Resumption(controller))
            .setBitmapLoader(CacheBitmapLoader(CoverBitmaps(this, graph.scope))).build()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setChannelName(R.string.channel_playback).build().apply { setSmallIcon(R.drawable.ic_notification) },
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        session?.release()
        session = null
        graph.player.release()
        super.onDestroy()
    }

    /** Play am Kopfhörer oder in den Schnelleinstellungen nach einem Neustart: Die Warteschlange ist schon da */
    private class Resumption(private val controller: PlayerController) : MediaSession.Callback {
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            info: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val exo = controller.exo
            if (exo.mediaItemCount == 0) return Futures.immediateFailedFuture(UnsupportedOperationException())
            val items = List(exo.mediaItemCount) { exo.getMediaItemAt(it) }
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(items, exo.currentMediaItemIndex, exo.currentPosition))
        }
    }
}

/** Leitet Benachrichtigung, Sperrbildschirm, Kopfhörertasten und Uhr über den [PlayerController] */
@OptIn(UnstableApi::class)
private class SessionPlayer(private val controller: PlayerController) : ForwardingPlayer(controller.exo) {
    override fun play() = controller.play()
    override fun pause() = controller.pause()
    override fun setPlayWhenReady(playWhenReady: Boolean) = if (playWhenReady) controller.play() else controller.pause()
    override fun seekToNext() = controller.next()
    override fun seekToNextMediaItem() = controller.next()
    override fun seekToPrevious() = controller.previous()
    override fun seekToPreviousMediaItem() = controller.previous()
    override fun seekTo(positionMs: Long) = controller.seek(positionMs / 1000.0)
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (mediaItemIndex != currentMediaItemIndex) controller.jump(mediaItemIndex)
        else if (positionMs != C.TIME_UNSET) controller.seek(positionMs / 1000.0)
    }

    // Die Warteschlange ändert nur der Controller
    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit

    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .removeAll(Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_STOP, Player.COMMAND_RELEASE).build()

    override fun isCommandAvailable(command: Int) = availableCommands.contains(command)
}
