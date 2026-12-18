package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.lookalikeDismissalPreferences
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/** Hold the detector between frames so an old match cannot hide behind an immediately completed refresh. */
class LookalikeMatchRefreshTest : ShotsComposeTest() {
    /** A profile refresh can retain a label only while the candidate inputs still match. */
    @Test
    fun keepsUnchangedMatchButHidesTheOldDismissTargetOnIdentityOrMetadataChanges() {
        val dispatcher = PausedDispatcher()
        val app = emptyAppState()
        app.setContactNickname(PEER_A, "Alice")
        var request by mutableStateOf(LookalikeMatchRequest(app, ACCOUNT_REF, PEER_B, listOf("Alice")))
        var follows by mutableStateOf(FollowedPeople.None)
        composeRule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides follows) {
                val match = rememberLookalikeMatch(request, dispatcher)
                Text(match?.match?.matchedDisplayLabel ?: "None")
            }
        }
        composeRule.onNodeWithText("None").assertExists()
        composeRule.runOnIdle { follows = FollowedPeople.of(emptyList(), ACCOUNT_HEX, ACCOUNT_REF) }
        // First prepare the index, then resolve the candidate.
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.onNodeWithText("Alice").assertExists()

        composeRule.runOnIdle { app.setContactNickname("c1".repeat(32), "Bob") }
        composeRule.onNodeWithText("Alice").assertExists()
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.onNodeWithText("Alice").assertExists()
        composeRule.runOnIdle { dispatcher.next() }

        composeRule.runOnIdle { request = request.copy(candidateLabels = listOf("Bob")) }
        composeRule.onNodeWithText("None").assertExists()
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.onNodeWithText("Bob").assertExists()
        composeRule.runOnIdle { request = request.copy(candidateHex = "c2".repeat(32)) }
        composeRule.onNodeWithText("None").assertExists()
        composeRule.runOnIdle { follows = FollowedPeople.of(listOf("c2".repeat(32)), ACCOUNT_HEX, ACCOUNT_REF) }
        // Discard the cancelled candidate lookup and compute the new trusted index.
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.onNodeWithText("None").assertExists()
    }

    /** Pause each lookup in turn to exercise Dismiss before, during and after a reference change. */
    @Test
    fun onlyTheCurrentPairCanBeDismissedAndDismissalTakesEffectBeforeReevaluation() {
        val dispatcher = PausedDispatcher()
        val app = emptyAppState()
        val replacement = "c1".repeat(32)
        app.setContactNickname(PEER_A, "Alice")
        val request = LookalikeMatchRequest(app, ACCOUNT_REF, PEER_B, listOf("Alice"))
        var follows by mutableStateOf(FollowedPeople.of(emptyList(), ACCOUNT_HEX, ACCOUNT_REF))
        composeRule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides follows) {
                rememberLookalikeMatch(request, dispatcher)?.let { notice ->
                    LookalikeWarningBanner(
                        match = notice.match,
                        dismissEnabled = notice.dismissEnabled,
                        onDismiss = notice::dismiss,
                    )
                }
            }
        }
        val dismiss = composeRule.onNodeWithTag(LOOKALIKE_WARNING_DISMISS_TAG)
        composeRule.runOnIdle { dispatcher.next() }
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertIsEnabled()
        composeRule.runOnIdle { follows = FollowedPeople.of(listOf(replacement), ACCOUNT_HEX, ACCOUNT_REF) }
        dismiss.assertIsNotEnabled()
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertIsNotEnabled()
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertIsEnabled()
        composeRule.runOnIdle {
            app.setContactNickname(PEER_A, "Bob")
            app.setContactNickname(replacement, "Alice")
        }
        dismiss.assertIsNotEnabled()
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertIsNotEnabled()
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertIsEnabled().performClick()
        dismiss.assertDoesNotExist()
        val saved = app.lookalikeDismissalPreferences.dismissedPairs(ACCOUNT_REF)
        assertEquals(setOf(PEER_B to replacement), saved)
        composeRule.runOnIdle { dispatcher.next() }
        dismiss.assertDoesNotExist()
    }

    private class PausedDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        /** Hold the next lookup until the test has inspected the pending UI. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued.addLast(block)
        }

        /** Release a single stage so index and candidate results arrive separately. */
        fun next() = queued.removeFirst().run()
    }
}
