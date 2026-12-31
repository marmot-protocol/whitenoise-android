package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.collectTrustedContactIndex
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentTranscriptHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    /** Another account that gets the same label starts without marks, badges and trusted agents of the earlier one. */
    @Test
    fun anAccountThatTakesOverALabelInheritsNothing() {
        var badges = MyAgents.None
        var marks: MyAgentMarks? = null
        composeRule.setContent {
            badges = rememberMyAgents(state)
            marks = rememberMyAgentMarks(state)
        }
        composeRule.runOnIdle { checkNotNull(marks).set(AGENT, true) }
        composeRule.waitUntil(WAIT_MS) { badges.contains(AGENT) }
        assertTrue(AGENT in trusted())

        state.myAgentsStore.setMine(REPLACEMENT, OTHER_AGENT, mine = true)
        replaceAccount()
        composeRule.waitUntil(WAIT_MS) { badges.contains(OTHER_AGENT) }
        assertFalse("The badge belongs to the earlier account", badges.contains(AGENT))
        assertFalse("So does the trust", AGENT in trusted())

        state.myAgentsStore.removeAccounts(AccountResidueMatch.absentFrom(state.accounts))
        assertTrue("The earlier marks go with their account", stored().isEmpty())
        assertEquals(setOf(OTHER_AGENT), state.myAgentsStore.marked(REPLACEMENT))
    }

    /** A tap that still waits when another account takes over the label marks nothing for either of them. */
    @Test
    fun aWaitingChangeIsDroppedWhenItsAccountIsReplaced() {
        val marks = marks()
        val locked = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        state.mutationsScope.launch {
            state.withAccountLifetime {
                locked.complete(Unit)
                finish.await()
            }
        }
        composeRule.waitUntil(WAIT_MS) { locked.isCompleted }
        composeRule.runOnIdle { marks.set(AGENT, true) }
        replaceAccount()

        finish.complete(Unit)
        Thread.sleep(SETTLE_MS)
        composeRule.waitForIdle()
        assertTrue(stored().isEmpty())
        assertTrue(state.myAgentsStore.marked(REPLACEMENT).isEmpty())
    }

    /** A chat that opens before its account is active has that account's badges, and marks nothing until then. */
    @Test
    fun aChatOfAnotherAccountHasItsOwnMarks() {
        var open by mutableStateOf(ACCOUNT)
        var badges = MyAgents.None
        var marks: MyAgentMarks? = null
        state.myAgentsStore.setMine(checkNotNull(state.settingOwner()), AGENT, mine = true)
        composeRule.setContent {
            CompositionLocalProvider(*peopleRelationshipsFor(state)) {
                CompositionLocalProvider(*conversationAgentMarks(state, open)) {
                    badges = LocalMyAgents.current
                    marks = LocalMyAgentMarks.current
                }
            }
        }
        composeRule.waitUntil(WAIT_MS) { badges.contains(AGENT) }
        assertNotNull(marks)

        composeRule.runOnIdle { open = "another" }
        composeRule.waitForIdle()
        assertFalse("The badge belongs to the active account", badges.contains(AGENT))
        assertNull("So would a change", marks)
    }

    /** Publishes an account list in which the label belongs to another public key, and lets the screen hear of it. */
    private fun replaceAccount() {
        composeRule.runOnIdle {
            val replaced = state.accounts.map { it.copy(accountIdHex = REPLACEMENT.accountIdHex) }
            state.publishRefreshedAccountList(Result.success(replaced))
        }
        // Waiting for a condition alone never runs the main looper, which reports this write to the composition.
        composeRule.waitForIdle()
    }

    /** The accounts a lookalike is compared with for the label's current account. */
    private fun trusted(): Set<String> {
        val index = runBlocking { state.collectTrustedContactIndex(ACCOUNT, emptySet(), emptySet(), emptySet()) }
        return index.accountIds
    }

    /** The marks as the screens get them. */
    private fun marks(): MyAgentMarks {
        var marks: MyAgentMarks? = null
        composeRule.setContent { marks = rememberMyAgentMarks(state) }
        composeRule.waitForIdle()
        return checkNotNull(marks)
    }

    /** What is stored for the account. */
    private fun stored(): Set<String> {
        val owner = SettingOwner(ACCOUNT, AgentRecordingFixtures.VIEWER_ID)
        return state.myAgentsStore.marked(owner)
    }

    private companion object {
        const val ACCOUNT = "alice"
        const val WAIT_MS = 10_000L
        const val SETTLE_MS = 300L
        val AGENT = AgentRecordingFixtures.AGENT_ID
        val OTHER_AGENT = "1d".repeat(32)
        val REPLACEMENT = SettingOwner(ACCOUNT, "2e".repeat(32))
    }
}
