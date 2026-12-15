package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.junit4.ComposeTestRule
import kotlinx.coroutines.test.TestScope
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Wall-clock hang guard for chat-list waits that only bound progress, never a deadline. A wait needs a few polls,
 * each draining Android Main and a Compose frame of the mounted list. Compose's 1 s default fails whenever a loaded
 * CI runner stalls the test JVM that long, at whichever wait is in flight.
 */
internal const val CHATS_PROGRESS_WAIT_MILLIS = 10_000L

/** Drives [scope]'s scheduler and Android Main between Compose frames until [ready] holds. */
internal fun ComposeTestRule.awaitChatsProgress(
    scope: TestScope,
    ready: () -> Boolean,
) = waitUntil(CHATS_PROGRESS_WAIT_MILLIS) {
    scope.testScheduler.runCurrent()
    ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
    scope.testScheduler.runCurrent()
    ready()
}
