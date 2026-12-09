package com.streamtube.app

import com.streamtube.app.player.PlaybackService
import com.streamtube.app.player.PlayerManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies that dismissing PiP keeps PlaybackService (and notification controls) alive while Recents swipe still cleans up. */
class PlaybackLifecycleTest {
    @Test fun pipDismissKeepsServiceAliveWhilePlaying() {
        assertFalse(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = true,
                backgroundPlay = true,
                fromPipDismiss = true,
            )
        )
    }

    @Test fun pipDismissKeepsServiceAliveWhilePaused() {
        assertFalse(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = false,
                backgroundPlay = true,
                fromPipDismiss = true,
            )
        )
    }

    @Test fun pipDismissKeepsNotificationControlsEvenWhenBackgroundPlayOff() {
        assertFalse(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = false,
                backgroundPlay = false,
                fromPipDismiss = true,
            )
        )
        assertFalse(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = true,
                backgroundPlay = false,
                fromPipDismiss = true,
            )
        )
    }

    @Test fun pipDismissWithNoMediaStillStopsService() {
        assertTrue(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = false,
                playWhenReady = false,
                backgroundPlay = true,
                fromPipDismiss = true,
            )
        )
    }

    @Test fun recentsSwipeKeepsServiceOnlyWhenActivelyPlayingInBackground() {
        assertFalse(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = true,
                backgroundPlay = true,
                fromPipDismiss = false,
            )
        )
        assertTrue(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = false,
                backgroundPlay = true,
                fromPipDismiss = false,
            )
        )
        assertTrue(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = true,
                playWhenReady = true,
                backgroundPlay = false,
                fromPipDismiss = false,
            )
        )
        assertTrue(
            PlaybackService.shouldStopOnTaskRemoved(
                hasMedia = false,
                playWhenReady = true,
                backgroundPlay = true,
                fromPipDismiss = false,
            )
        )
    }

    @Test fun pipDismissGraceWindowBoundaries() {
        val t0 = 10_000L
        assertFalse(PlayerManager.isWithinPipDismissWindow(0L, t0))
        assertTrue(PlayerManager.isWithinPipDismissWindow(t0, t0))
        assertTrue(PlayerManager.isWithinPipDismissWindow(t0, t0 + 500L))
        assertTrue(PlayerManager.isWithinPipDismissWindow(t0, t0 + PlayerManager.PIP_DISMISS_GRACE_MS))
        assertFalse(PlayerManager.isWithinPipDismissWindow(t0, t0 + PlayerManager.PIP_DISMISS_GRACE_MS + 1L))
        assertFalse(PlayerManager.isWithinPipDismissWindow(t0, t0 - 1L))
    }
}
