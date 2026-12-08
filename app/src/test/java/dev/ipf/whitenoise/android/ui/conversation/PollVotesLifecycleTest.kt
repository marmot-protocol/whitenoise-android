package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Drives the production votes host through a stopped activity with the composition retained. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PollVotesLifecycleTest : PollMessageTestFixtures() {
    @get:Rule val compose = createComposeRule()

    /** Releases any test-owned projection stream and conversation work. */
    @After
    fun clearController() {
        closeProjectionStream()
        pollController.onCleared()
    }

    /** A poll deadline passed while stopped is reconciled on START, without an active timer during STOP. */
    @Test
    fun retainedVotesSheetChecksTheExpiredPollOnStart() {
        val lifecycle = StartedScreen()
        val base = pollMessage(mine = true)
        val expiry = (pollClockMillis / 1_000L + 60L).toULong()
        val item = base.copy(record = base.record.copy(direction = "sent", retentionExpiresAt = expiry))
        retain(item)
        pollVotesResponder = { PollVotePageFfi(emptyList(), false) }
        val host = PollVotesHostState()
        val owner =
            PollMessageActionOwner(
                accountRef = pollState.activeAccountRef,
                groupId = pollController.group.groupIdHex,
                messageId = item.record.messageIdHex,
            )
        host.show(owner, checkNotNull(item.projected?.poll))
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    PollVotesHost(host, pollController, pollState)
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            assertNotNull(host.open)
            lifecycle.lifecycle.currentState = Lifecycle.State.CREATED
            pollController.removeProjectedRecord(item.record.messageIdHex)
            pollClockMillis += 120_000L
        }
        compose.mainClock.advanceTimeBy(61_000L)
        compose.runOnIdle {
            assertNotNull("STOP suspends polling even though the retained poll expired", host.open)
            lifecycle.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertNull("START reconciles the latest wall-clock deadline", host.open) }
    }

    /** The retained composition receives the same foreground edges as the conversation screen. */
    private class StartedScreen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
