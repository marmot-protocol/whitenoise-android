package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.test.junit4.ComposeTestRule

/**
 * [ComposeTestRule.waitUntil] without its 10 ms real sleep per poll: while the main clock auto-advances, each poll
 * moves it one frame, so waiting out a virtual-time delay costs only the frames. Use it only where everything the
 * condition waits for runs on Main or the compose clock; a wait on a real worker thread needs waitUntil.
 */
internal fun ComposeTestRule.awaitFrames(
    maxFrames: Int = DEFAULT_MAX_FRAMES,
    condition: () -> Boolean,
) {
    repeat(maxFrames) {
        if (condition()) return
        if (mainClock.autoAdvance) mainClock.advanceTimeByFrame()
    }
    check(condition()) { "condition not met within $maxFrames frames" }
}

private const val DEFAULT_MAX_FRAMES = 1_000
