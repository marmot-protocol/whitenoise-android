package dev.ipf.whitenoise.android.ui.common

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentTranscriptHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A change to a mark never outlives the account it was made for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MyAgentMarkAccountTest {
    @get:Rule val composeRule = createComposeRule()

    private val state = AgentTranscriptHarness().appState("Claude")

    /** Ends the jobs the app state started. */
    @After
    fun release() {
        state.runtimeMirrors.blocks.stop()
        state.mutationsScope.cancel()
    }

    /** Without a removal the change is stored. */
    @Test
    fun aChangeIsStoredForItsAccount() {
        val marks = marks()
        composeRule.runOnIdle { marks.set(AGENT, true) }
        composeRule.waitUntil(WAIT_MS) { stored().isNotEmpty() }
    }

    /** A tap during the removal waits for it, then finds the account gone. */
    @Test
    fun aChangeDuringAccountRemovalDoesNotBringTheMarkBack() {
        val marks = marks()
        val removing = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        state.mutationsScope.launch {
            state.withAccountLifetime {
                removing.complete(Unit)
                finish.await()
                state.clearActiveAccountForPendingSetup(ACCOUNT)
                state.myAgentsStore.removeAccounts(AccountResidueMatch.departing(ACCOUNT, null))
            }
        }
        composeRule.waitUntil(WAIT_MS) { removing.isCompleted }

        composeRule.runOnIdle { marks.set(AGENT, true) }
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
        assertTrue("A change waits while the account is being removed", stored().isEmpty())

        finish.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { state.activeAccountRef == null }
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
        assertTrue("The mark must not come back", stored().isEmpty())
    }

    /** The marks as the screens get them. */
    private fun marks(): MyAgentMarks {
        var marks: MyAgentMarks? = null
        composeRule.setContent { marks = rememberMyAgentMarks(state) }
        composeRule.waitForIdle()
        return checkNotNull(marks)
    }

    /** What is stored for the account. */
    private fun stored(): Set<String> = state.myAgentsStore.marked(ACCOUNT)

    private companion object {
        const val ACCOUNT = "alice"
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 300L
        val AGENT = AgentRecordingFixtures.AGENT_ID
    }
}
