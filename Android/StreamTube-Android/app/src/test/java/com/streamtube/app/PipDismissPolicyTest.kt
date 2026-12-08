package com.streamtube.app

import com.streamtube.app.player.PipDismissPolicy
import com.streamtube.app.player.TaskRemovedAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipDismissPolicyTest {
    @Test fun closingPipKeepsServiceAndNotification() {
        // Playing or paused, background play on or off: closing the PiP window only pauses.
        for (playing in listOf(true, false)) for (bg in listOf(true, false)) {
            assertEquals(
                TaskRemovedAction.PauseKeepNotification,
                PipDismissPolicy.onTaskRemoved(hasMedia = true, playWhenReady = playing, backgroundPlay = bg, pipDismiss = true),
            )
        }
    }

    @Test fun swipingFromRecentsKeepsOldBehaviour() {
        assertEquals(TaskRemovedAction.KeepPlaying, PipDismissPolicy.onTaskRemoved(true, playWhenReady = true, backgroundPlay = true, pipDismiss = false))
        assertEquals(TaskRemovedAction.StopService, PipDismissPolicy.onTaskRemoved(true, playWhenReady = false, backgroundPlay = true, pipDismiss = false))
        assertEquals(TaskRemovedAction.StopService, PipDismissPolicy.onTaskRemoved(true, playWhenReady = true, backgroundPlay = false, pipDismiss = false))
    }

    @Test fun nothingLoadedAlwaysStops() {
        assertEquals(TaskRemovedAction.StopService, PipDismissPolicy.onTaskRemoved(false, playWhenReady = true, backgroundPlay = true, pipDismiss = true))
    }

    @Test fun pipDismissDetection() {
        val now = 100_000L
        // The task removal can arrive while the activity still reports PiP.
        assertTrue(PipDismissPolicy.isPipDismiss(inPip = true, dismissedAtMs = 0, nowMs = now))
        assertTrue(PipDismissPolicy.isPipDismiss(inPip = false, dismissedAtMs = now - 1_000, nowMs = now))
        assertFalse(PipDismissPolicy.isPipDismiss(inPip = false, dismissedAtMs = 0, nowMs = now))
        assertFalse(PipDismissPolicy.isPipDismiss(inPip = false, dismissedAtMs = now - PipDismissPolicy.DISMISS_WINDOW_MS - 1, nowMs = now))
    }
}
