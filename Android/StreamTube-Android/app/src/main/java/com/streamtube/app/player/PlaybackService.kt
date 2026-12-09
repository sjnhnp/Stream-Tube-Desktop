package com.streamtube.app.player

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.streamtube.app.MainActivity
import com.streamtube.app.StreamTubeApp

/**
 * Publishes the shared player as a media session: notification controls, lock screen,
 * Bluetooth buttons and Android Auto-style controllers, and background playback.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val manager = (application as StreamTubeApp).container.player
        val forwarding = QueuePlayer(manager.player, manager)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_PLAYER, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, forwarding).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val container = (application as StreamTubeApp).container
        val manager = if (container.isPlayerInitialized()) container.player else null
        val p = session?.player
        val backgroundPlay = container.settings.current.backgroundPlay
        val hasMedia = p != null && (p.mediaItemCount > 0 || manager?.state?.value?.current != null)
        val fromPipDismiss = manager != null && (manager.inPictureInPicture || manager.wasPipRecentlyDismissed())
        if (shouldStopOnTaskRemoved(hasMedia, p?.playWhenReady == true, backgroundPlay, fromPipDismiss)) {
            container.releaseMediaSession()
            pauseAllPlayersAndStopSelf()
        } else if (fromPipDismiss && p != null && p.playWhenReady &&
            PlayerManager.shouldPauseOnPipDismiss(backgroundPlay, container.settings.current.pipDismissAction)
        ) {
            // If onTaskRemoved arrived before MainActivity's PiP dismiss callback, still honor
            // the PiP dismiss pause policy while keeping the media session notification alive.
            p.pause()
        }
    }

    override fun onDestroy() {
        session?.run { release() }
        session = null
        super.onDestroy()
    }

    companion object {
        /**
         * Decides whether [PlaybackService] should tear down when Android removes a task.
         * Closing a PiP window removes the pinned task too: keep the service (and notification
         * playback controls) alive whenever media is loaded, matching native YouTube behavior.
         * Swiping the app away from Recents still stops the service unless background playback
         * is actively running.
         */
        internal fun shouldStopOnTaskRemoved(
            hasMedia: Boolean,
            playWhenReady: Boolean,
            backgroundPlay: Boolean,
            fromPipDismiss: Boolean,
        ): Boolean {
            if (!hasMedia) return true
            if (fromPipDismiss) return false
            return !playWhenReady || !backgroundPlay
        }
    }
}

/** Routes next / previous from the notification to the app's own queue. */
private class QueuePlayer(player: Player, private val manager: PlayerManager) : ForwardingPlayer(player) {
    override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
        .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        .build()

    override fun isCommandAvailable(command: Int): Boolean = when (command) {
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
        else -> super.isCommandAvailable(command)
    }

    override fun hasNextMediaItem() = manager.state.value.hasNext
    override fun hasPreviousMediaItem() = manager.state.value.hasPrevious
    override fun seekToNext() = manager.next()
    override fun seekToNextMediaItem() = manager.next()
    override fun seekToPrevious() = manager.previous()
    override fun seekToPreviousMediaItem() = manager.previous()
}
