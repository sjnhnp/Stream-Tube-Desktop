package com.streamtube.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.streamtube.app.StreamTubeActivity
import com.streamtube.app.StreamTubeApp
import com.streamtube.app.data.net.Http
import com.streamtube.app.util.DeviceProfile

/**
 * Publishes the shared player as a media session: notification controls, lock screen,
 * Bluetooth buttons and Android Auto-style controllers, and background playback.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val manager = (application as StreamTubeApp).container.player
        val forwarding = QueuePlayer(manager.player, manager)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, StreamTubeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(StreamTubeActivity.EXTRA_OPEN_PLAYER, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, forwarding)
            .setSessionActivity(open)
            .setBitmapLoader(SafeMediaBitmapLoader(this))
            .build()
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

/**
 * Bounded, proxy-aware [BitmapLoader] for [MediaSession].
 *
 * 1. Pre-scales notification / lock-screen artwork strictly below Android's
 *    `config_mediaMetadataBitmapMaxSize` so `android.media.MediaMetadata.Builder.build()`
 *    never invokes `scaleBitmap()`. This avoids a crash on mid-2025 Android 15 custom ROMs
 *    (e.g. Evolution X 10.7 / crDroid builds prior to Jul 19 2025) where `scaleBitmap()`
 *    recycles a bitmap shared across Media3's `DISPLAY_ICON` and `ALBUM_ART` keys and throws
 *    `IllegalArgumentException: cannot use a recycled source in createBitmap`.
 * 2. Keeps an unshared master bitmap per URI and hands out a fresh copy on cache hits, so
 *    even if a ROM ever recycles a metadata bitmap, subsequent updates never observe a recycled
 *    cached instance.
 * 3. Fetches artwork through [Http.client] so user proxy / IPv4-only settings apply here too.
 */
@UnstableApi
internal class SafeMediaBitmapLoader(
    context: Context,
    private val maxDimensionPx: Int = resolveMaxMediaBitmapPx(context),
) : BitmapLoader {
    private val executor = DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get()
    private val delegate = DataSourceBitmapLoader(
        executor,
        OkHttpDataSource.Factory(Http.client).setUserAgent(Http.BROWSER_UA),
        /* options = */ null,
        maxDimensionPx,
    )

    @Volatile private var cachedUri: Uri? = null
    @Volatile private var cachedMaster: Bitmap? = null

    override fun supportsMimeType(mimeType: String): Boolean = delegate.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
        Futures.transform(delegate.decodeBitmap(data), { bmp -> ensureBoundedBitmap(bmp, maxDimensionPx) }, executor)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val master = cachedMaster
        if (uri == cachedUri && master != null && !master.isRecycled) {
            val copy = runCatching { master.copy(master.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull()
            if (copy != null && !copy.isRecycled) {
                return Futures.immediateFuture(copy)
            }
        }
        return Futures.transform(delegate.loadBitmap(uri), { raw ->
            val bounded = ensureBoundedBitmap(raw, maxDimensionPx)
            val safeCopy = runCatching { bounded.copy(bounded.config ?: Bitmap.Config.ARGB_8888, false) }.getOrNull()
            if (safeCopy != null && !safeCopy.isRecycled) {
                cachedUri = uri
                cachedMaster = bounded
                safeCopy
            } else {
                bounded
            }
        }, executor)
    }

    companion object {
        internal fun resolveMaxMediaBitmapPx(context: Context): Int {
            val res = context.resources
            val id = res.getIdentifier("config_mediaMetadataBitmapMaxSize", "dimen", "android")
            val sysMax = if (id != 0) runCatching { res.getDimensionPixelSize(id) }.getOrDefault(320) else 320
            return clampMaxMediaBitmapPx(sysMax, DeviceProfile.isLowRam(context))
        }

        internal fun clampMaxMediaBitmapPx(sysMaxPx: Int, lowRam: Boolean): Int {
            val cap = if (lowRam) 256 else 512
            val safeSys = if (sysMaxPx > 0) sysMaxPx else 320
            // Stay strictly below sysMax so MediaMetadata.Builder.build() never invokes scaleBitmap().
            return minOf((safeSys - 1).coerceAtLeast(128), cap)
        }

        internal fun scaledDimensions(width: Int, height: Int, maxDimensionPx: Int): Pair<Int, Int> {
            val max = maxDimensionPx.coerceAtLeast(1)
            if (width <= 0 || height <= 0 || (width <= max && height <= max)) return width to height
            val scale = minOf(max.toFloat() / width.toFloat(), max.toFloat() / height.toFloat())
            val dstW = (width * scale).toInt().coerceIn(1, max)
            val dstH = (height * scale).toInt().coerceIn(1, max)
            return dstW to dstH
        }

        internal fun ensureBoundedBitmap(bmp: Bitmap, maxDimensionPx: Int): Bitmap {
            require(!bmp.isRecycled) { "Decoded artwork bitmap was already recycled" }
            val (dstW, dstH) = scaledDimensions(bmp.width, bmp.height, maxDimensionPx)
            if (dstW == bmp.width && dstH == bmp.height) return bmp
            return Bitmap.createScaledBitmap(bmp, dstW, dstH, true)
        }
    }
}
