package com.streamtube.app

import androidx.compose.ui.unit.dp
import com.streamtube.app.player.PlaybackService
import com.streamtube.app.player.PlayerManager
import com.streamtube.app.player.SafeMediaBitmapLoader
import com.streamtube.app.ui.screens.watch.computeExpandedVideoHeight
import org.junit.Assert.assertEquals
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

    @Test fun pipDismissPausePolicyMatchesBackgroundAndSetting() {
        assertTrue(PlayerManager.shouldPauseOnPipDismiss(backgroundPlay = true, pipDismissAction = "pause"))
        assertFalse(PlayerManager.shouldPauseOnPipDismiss(backgroundPlay = true, pipDismissAction = "continue"))
        assertTrue(PlayerManager.shouldPauseOnPipDismiss(backgroundPlay = false, pipDismissAction = "pause"))
        assertTrue(PlayerManager.shouldPauseOnPipDismiss(backgroundPlay = false, pipDismissAction = "continue"))
        assertTrue(PlayerManager.shouldPauseOnPipDismiss(backgroundPlay = true, pipDismissAction = "unknown"))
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

    @Test fun expandedVideoHeightDoesNotCrashOnAndroid17PipExitFrame() {
        // Exact Pixel 8 Pro Android 17 PiP exit frame (562x316 px @ density 2.25):
        // Previously crashed with: Cannot coerce value to an empty range: maximum 84.26667.dp is less than minimum 140.5.dp.
        val fullW = (562f / 2.25f).dp
        val fullH = (316f / 2.25f).dp
        val h = computeExpandedVideoHeight(
            fullH = fullH,
            videoWExpanded = fullW,
            aspect = 16f / 9f,
            fullscreen = false,
            wide = false,
        )
        assertEquals(84.26667f, h.value, 0.01f)
    }

    @Test fun expandedVideoHeightHandlesPortraitLandscapeCarAndZeroBounds() {
        // Standard portrait phone (411x891 dp): 16:9 stays 16:9, 21:9 clamps to 16:9 min, 9:16 caps at 60% height.
        val h16x9 = computeExpandedVideoHeight(891.dp, 411.dp, 16f / 9f, fullscreen = false, wide = false)
        assertEquals(411f * 9f / 16f, h16x9.value, 0.01f)
        val h21x9 = computeExpandedVideoHeight(891.dp, 411.dp, 21f / 9f, fullscreen = false, wide = false)
        assertEquals(411f * 9f / 16f, h21x9.value, 0.01f)
        val h9x16 = computeExpandedVideoHeight(891.dp, 411.dp, 9f / 16f, fullscreen = false, wide = false)
        assertEquals(891f * 0.6f, h9x16.value, 0.01f)

        // Compact landscape car / split-screen window (680x400 dp, wide=false): caps safely at 60% height.
        val hCompact = computeExpandedVideoHeight(400.dp, 680.dp, 16f / 9f, fullscreen = false, wide = false)
        assertEquals(240f, hCompact.value, 0.01f)

        // Wide tablet and fullscreen paths.
        val hWide = computeExpandedVideoHeight(600.dp, 500.dp, 16f / 9f, fullscreen = false, wide = true)
        assertEquals(500f * 9f / 16f, hWide.value, 0.01f)
        val hFull = computeExpandedVideoHeight(400.dp, 800.dp, 16f / 9f, fullscreen = true, wide = false)
        assertEquals(400f, hFull.value, 0.01f)

        // Zero / negative transient bounds never throw.
        assertEquals(0f, computeExpandedVideoHeight(0.dp, 0.dp, 16f / 9f, fullscreen = false, wide = false).value, 0.001f)
        assertEquals(0f, computeExpandedVideoHeight((-10).dp, 200.dp, 0f, fullscreen = false, wide = false).value, 0.001f)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaBitmapLimitStaysStrictlyBelowFrameworkThreshold() {
        // Evolution X / AOSP 320px threshold -> 319px so MediaMetadata.Builder.scaleBitmap() never triggers.
        assertEquals(319, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(320, lowRam = false))
        assertEquals(256, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(320, lowRam = true))
        // High-DPI 320dp (~840px) threshold -> capped to 512px (256px on low-RAM car devices).
        assertEquals(512, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(840, lowRam = false))
        assertEquals(256, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(840, lowRam = true))
        // Small or invalid threshold clamps safely.
        assertEquals(255, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(256, lowRam = false))
        assertEquals(128, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(64, lowRam = false))
        assertEquals(319, SafeMediaBitmapLoader.clampMaxMediaBitmapPx(0, lowRam = false))
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun mediaBitmapScalingPreservesAspectAndEnforcesBounds() {
        assertEquals(319 to 179, SafeMediaBitmapLoader.scaledDimensions(1280, 720, 319))
        assertEquals(512 to 288, SafeMediaBitmapLoader.scaledDimensions(1280, 720, 512))
        assertEquals(179 to 319, SafeMediaBitmapLoader.scaledDimensions(720, 1280, 319))
        assertEquals(300 to 200, SafeMediaBitmapLoader.scaledDimensions(300, 200, 319))
    }
}
