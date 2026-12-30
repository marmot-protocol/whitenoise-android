package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The user's own "Your agent" choice: never made without the full key on screen, and undone with one tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MyAgentMarkTest {
    @get:Rule val composeRule = createComposeRule()

    private val marks = FakeMarks()

    /** Nothing is marked before the user confirms the full key. */
    @Test
    fun markingAsksToCompareTheFullKeyFirst() {
        setMarkContent { MyAgentMarkSwitch(AGENT_ID) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOff().performClick()

        assertTrue("Turning the switch on alone must not mark", marks.changes.isEmpty())
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsNotEnabled().performClick()
        assertTrue("Nothing can be confirmed before the key is shown", marks.changes.isEmpty())

        marks.key.complete(NPUB)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MY_AGENT_KEY_TEST_TAG, useUnmergedTree = true).assertTextEquals(NPUB)
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsEnabled().performClick()

        assertEquals(listOf(AGENT_ID to true), marks.changes)
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOn()
    }

    /** A key that cannot be shown cannot be compared, so the mark stays impossible. */
    @Test
    fun anUnknownKeyCannotBeConfirmed() {
        marks.key.complete(null)
        setMarkContent { MyAgentMarkSwitch(AGENT_ID) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).performClick()
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsNotEnabled()
        assertTrue(marks.changes.isEmpty())
    }

    /** A failed look at the key ends in Retry rather than an endless wait, and a second look can succeed. */
    @Test
    fun aFailedKeyCanBeTriedAgain() {
        marks.key.complete(null)
        setMarkContent { MyAgentMarkSwitch(AGENT_ID) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).performClick()
        composeRule.onNodeWithText("Unavailable").assertIsDisplayed()
        composeRule.onNodeWithTag(MY_AGENT_KEY_RETRY_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsNotEnabled()

        marks.key = CompletableDeferred()
        composeRule.onNodeWithTag(MY_AGENT_KEY_RETRY_TEST_TAG).performClick()
        composeRule.onNodeWithTag(MY_AGENT_KEY_RETRY_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsNotEnabled()

        marks.key.complete(NPUB)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(MY_AGENT_KEY_TEST_TAG, useUnmergedTree = true).assertTextEquals(NPUB)
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertIsEnabled().performClick()
        assertEquals(listOf(AGENT_ID to true), marks.changes)
    }

    /** Taking the mark back works at once. */
    @Test
    fun unmarkingNeedsNoQuestion() {
        marks.mine.value = MyAgents(setOf(AGENT_ID))
        setMarkContent { MyAgentMarkSwitch(AGENT_ID) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOn().performClick()
        assertEquals(listOf(AGENT_ID to false), marks.changes)
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertDoesNotExist()
    }

    /** Key review already shows the full key to be compared. */
    @Test
    fun aKeyOnScreenIsNotAskedForTwice() {
        setMarkContent { MyAgentMarkSwitch(AGENT_ID, keyShown = true) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).performClick()
        assertEquals(listOf(AGENT_ID to true), marks.changes)
    }

    /** An account switch must not carry an open question over to the next account. */
    @Test
    fun anotherAccountClosesTheQuestion() {
        val next = FakeMarks()
        val current = mutableStateOf<MyAgentMarks?>(marks)
        composeRule.setContent {
            CompositionLocalProvider(LocalMyAgentMarks provides current.value) {
                WhiteNoiseTheme { MyAgentMarkSwitch(AGENT_ID) }
            }
        }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).performClick()
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertExists()

        composeRule.runOnIdle { current.value = next }
        composeRule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle { current.value = null }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertDoesNotExist()
        assertTrue(marks.changes.isEmpty() && next.changes.isEmpty())
    }

    /** A person's profile has no switch. */
    @Test
    fun aProfileOffersTheMarkOnlyForAgents() {
        val shown = mutableStateOf(HUMAN_ID)
        setMarkContent { ProfileMyAgentMark(shown.value) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertDoesNotExist()
        composeRule.runOnIdle { shown.value = AGENT_ID }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertExists()
    }

    /** Shows [content] with marks that record what is changed. */
    private fun setMarkContent(content: @Composable () -> Unit) =
        composeRule.setContent {
            CompositionLocalProvider(
                LocalMyAgentMarks provides marks,
                LocalMyAgents provides marks.mine.value,
                LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(AGENT_ID)),
            ) {
                WhiteNoiseTheme { content() }
            }
        }

    private class FakeMarks : MyAgentMarks {
        var key = CompletableDeferred<String?>()
        val changes = mutableListOf<Pair<String, Boolean>>()
        val mine = mutableStateOf(MyAgents.None)

        /** Waits until the test supplies the key. */
        override suspend fun publicKey(accountIdHex: String): String? = key.await()

        /** Records the change. */
        override fun set(
            accountIdHex: String,
            mine: Boolean,
        ) {
            changes += accountIdHex to mine
            this.mine.value = MyAgents(if (mine) setOf(accountIdHex) else emptySet())
        }
    }

    private companion object {
        val AGENT_ID = "a".repeat(64)
        val HUMAN_ID = "b".repeat(64)
        val NPUB = "npub1" + "a".repeat(58)
    }
}
