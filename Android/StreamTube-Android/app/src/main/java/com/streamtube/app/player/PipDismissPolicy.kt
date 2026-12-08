package com.streamtube.app.player

/** What the playback service does when the app's task is removed. */
enum class TaskRemovedAction {
    /** Background play: keep playing with the notification. */
    KeepPlaying,
    /** The picture-in-picture window was closed: pause, but keep the service and its notification. */
    PauseKeepNotification,
    /** Swiped away from Recents (or nothing loaded): stop the service and clear the notification. */
    StopService,
}

/**
 * Closing the picture-in-picture window (its X, or dragging it away) removes the app's only task,
 * just like swiping it out of Recents. Like YouTube, closing PiP only closes the window: playback
 * pauses, the notification stays and the process (with the player) stays alive, so reopening the
 * app resumes where it was instead of cold starting.
 */
object PipDismissPolicy {
    /** How long after the PiP window closed a task removal still counts as that close. */
    const val DISMISS_WINDOW_MS = 5_000L

    /**
     * [inPip]: the activity still reports PiP (the task removal can arrive before the mode change).
     * [dismissedAtMs]: when the activity saw PiP closed (0 = never), on the [nowMs] clock.
     */
    fun isPipDismiss(inPip: Boolean, dismissedAtMs: Long, nowMs: Long): Boolean =
        inPip || (dismissedAtMs > 0 && nowMs - dismissedAtMs in 0..DISMISS_WINDOW_MS)

    fun onTaskRemoved(hasMedia: Boolean, playWhenReady: Boolean, backgroundPlay: Boolean, pipDismiss: Boolean): TaskRemovedAction = when {
        !hasMedia -> TaskRemovedAction.StopService
        pipDismiss -> TaskRemovedAction.PauseKeepNotification
        playWhenReady && backgroundPlay -> TaskRemovedAction.KeepPlaying
        else -> TaskRemovedAction.StopService
    }
}
