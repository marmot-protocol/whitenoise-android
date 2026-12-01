package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_REACTION_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.conversation.reactions.REACTION_PILL_TEST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Poll discussion shares native reaction admission, rollback and emoji-scoped removal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class PollMessageReactionsTest : PollMessageTestFixtures(Dispatchers.Unconfined) {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())
    private val menuOpen = mutableStateOf(false)

    @Before fun bindRoster() = runTest { pollController.retryMembers() }

    @After fun clearController() {
        pollController.onCleared()
    }

    @Test fun closedPollQuickReactionDetailsAndRemovalPreserveVotes() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        advanceReactionQuietPeriod()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        stubPublishedReactionDetails(item, "👍")
        // Exercise the pill's action contract independently of the retiring menu and chip entry animation.
        composeRule
            .onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        // Canonical details now load on IO; settle its continuation as well as the Compose frame.
        awaitOwnReactionRow(item.record.messageIdHex)
        composeRule.onNodeWithText("Tap to remove").performClick()
        advanceReactionQuietPeriod()
        composeRule.waitUntil { recordedCalls().any { it.first == "unreactFromMessageMatching" } }
        composeRule.runOnIdle {
            assertEquals(
                listOf("personal", item.record.groupIdHex, item.record.messageIdHex),
                recordedCalls().first { it.first == "messageReactions" }.second,
            )
            assertEquals(
                listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "👍"),
                recordedCalls().first { it.first == "reactToMessage" }.second.take(4),
            )
            assertEquals(
                listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "👍"),
                recordedCalls().single { it.first == "unreactFromMessageMatching" }.second.take(4),
            )
            assertTrue(recordedCalls().none { it.first == "castPollVote" })
            assertEquals(emptyList<String>(), item.projected?.poll?.localSelection)
            assertEquals(0uL, item.projected?.poll?.participants)
        }
    }

    /** A hold on a bubble's pill is the message row's hold: it offers the menu's reactions, never the reactor sheet. */
    @Test fun pillHoldOpensMessageReactionsWithoutDetails() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        advanceReactionQuietPeriod()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        stubPublishedReactionDetails(item, "👍")
        composeRule.runOnIdle { assertFalse(menuOpen.value) }
        composeRule
            .onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true)
            .performTouchInput { longClick() }
        advanceReactionQuietPeriod()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.runOnIdle { assertTrue(menuOpen.value) }
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").assertExists()
        composeRule.onNodeWithText("Tap to remove").assertDoesNotExist()
        assertEquals(1, recordedCalls().count { it.first == "reactToMessage" })
        assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
    }

    @Test fun fullPickerReactionKeepsOriginalTargetAndDoesNotVote() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithContentDescription("Open emoji picker").performClick()
        // The real picker loads its catalog on IO; Compose idleness alone does not await that work.
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("😀").fetchSemanticsNodes().size == 1
        }
        composeRule.onNodeWithText("😀").performClick()
        advanceReactionQuietPeriod()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        assertEquals(
            listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "😀"),
            recordedCalls().first { it.first == "reactToMessage" }.second.take(4),
        )
        assertTrue(recordedCalls().none { it.first == "castPollVote" })
    }

    @Test fun removedTargetCannotReceiveQueuedQuickReaction() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.runOnIdle { pollController.removeProjectedRecord(item.record.messageIdHex) }
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.runOnIdle { assertTrue(recordedCalls().none { it.first == "reactToMessage" }) }
    }

    @Test fun nativeFailureRollsBackOptimisticPollReaction() {
        val item = render()
        reactionFailure = IllegalStateException("rejected fixture reaction")
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        advanceReactionQuietPeriod()
        composeRule.waitUntil {
            shadowOf(Looper.getMainLooper()).idle()
            recordedCalls().any { it.first == "reactToMessage" } &&
                pollController.reactions[item.record.messageIdHex].isNullOrEmpty()
        }
        composeRule.runOnIdle { assertTrue(recordedCalls().none { it.first == "castPollVote" }) }
    }

    @Test fun removedPollDuringQuietPeriodDiscardsQueuedReaction() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.runOnIdle {
            assertTrue(pollController.reactions[item.record.messageIdHex].orEmpty().any { it.mine })
            pollController.removeProjectedRecord(item.record.messageIdHex)
        }
        assertQueuedReactionDiscarded(item.record.messageIdHex)
    }

    @Test fun expiredPollDuringQuietPeriodDiscardsQueuedReaction() {
        val item = render()
        openMenu(item.record.messageIdHex)
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.runOnIdle {
            assertTrue(pollController.reactions[item.record.messageIdHex].orEmpty().any { it.mine })
            retain(item.copy(record = item.record.copy(retentionExpiresAt = 1uL)))
        }
        assertQueuedReactionDiscarded(item.record.messageIdHex)
    }

    /**
     * The local-intent callback fires at optimistic acceptance, once the reaction is mine and before the native
     * reactToMessage call.
     */
    @Test fun localIntentCallbackRunsAtOptimisticAcceptanceBeforeNativeMutation() =
        runTest {
            val item = render()
            val accepted = mutableListOf<Boolean>()
            pollController.toggleReaction("👍", item.record, onLocalIntent = { added ->
                accepted += added
                assertTrue(pollController.reactions[item.record.messageIdHex].orEmpty().any { it.mine })
                assertTrue(recordedCalls().none { it.first == "reactToMessage" })
            })
            assertEquals(listOf(true), accepted)
            assertEquals(1, recordedCalls().count { it.first == "reactToMessage" })
        }

    @Test fun queuedRemovalRechecksAvailabilityBeforeRetractingEmoji() =
        runTest {
            val item = render()
            pollController.toggleReaction("👍", item.record)
            var available = true
            var admissionChecks = 0
            val removal =
                async(start = CoroutineStart.UNDISPATCHED) {
                    pollController.toggleReaction("👍", item.record) {
                        admissionChecks++
                        available
                    }
                }
            available = false
            removal.await()
            assertEquals(1, admissionChecks)
            assertEquals(1, recordedCalls().count { it.first == "reactToMessage" })
            assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
        }

    @Test fun pollRemovedDuringGroupLockWaitDoesNotReachNative() =
        runTest {
            val item = render()
            val owner = PollMessageActionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
            val release = CompletableDeferred<Unit>()
            val lockHolder =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    pollState.withGroupCommitLock("personal", item.record.groupIdHex) { release.await() }
                }
            val reaction =
                async(start = CoroutineStart.UNDISPATCHED) {
                    pollController.toggleReaction("👍", item.record) {
                        currentPollActionTarget(pollController, owner) != null
                    }
                }
            advanceTimeBy(200L)
            runCurrent()
            assertTrue(pollController.reactions[item.record.messageIdHex].orEmpty().any { it.mine })
            pollController.removeProjectedRecord(item.record.messageIdHex)
            release.complete(Unit)
            lockHolder.join()
            reaction.await()
            assertTrue(pollController.reactions[item.record.messageIdHex].isNullOrEmpty())
            assertTrue(recordedCalls().none { it.first == "reactToMessage" })
        }

    /** Reports the native-read and poll-admission state if the complete-details row does not appear. */
    private fun awaitOwnReactionRow(messageId: String) {
        try {
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithText("Tap to remove").fetchSemanticsNodes().size == 1
            }
        } catch (failure: ComposeTimeoutException) {
            val owner = PollMessageActionOwner("personal", pollController.group.groupIdHex, messageId)
            val admission =
                composeRule.runOnIdle {
                    val target = currentPollActionTarget(pollController, owner)
                    "canSend=${pollController.canSendMessages}, target=$target"
                }
            val roots = composeRule.onAllNodes(isRoot(), useUnmergedTree = true)
            val semantics = roots.fetchSemanticsNodes().indices.joinToString("\n") { roots[it].printToString() }
            throw AssertionError(
                "Reaction details did not show own removal. $admission\nNative calls: ${recordedCalls()}\n$semantics",
                failure,
            )
        }
    }

    private fun assertQueuedReactionDiscarded(target: String) {
        advanceReactionQuietPeriod()
        composeRule.waitUntil {
            shadowOf(Looper.getMainLooper()).idle()
            pollController.reactions[target].isNullOrEmpty()
        }
        assertTrue(recordedCalls().none { it.first == "reactToMessage" || it.first == "unreactFromMessageMatching" })
    }

    @Test fun pollReplyUsesExistingNativeComposerSendAndStableTarget() =
        runTest {
            val item = render()
            openMenu(item.record.messageIdHex)
            composeRule.onNodeWithText("Reply").performClick()
            composeRule.waitForIdle()
            pollController.send("I prefer soup")
            val call = recordedCalls().first { it.first == "replyToMessageWithClientToken" }.second
            assertEquals(
                listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "I prefer soup"),
                call.take(4),
            )
            assertTrue(recordedCalls().none { it.first == "castPollVote" })
        }

    /** App mutations use Android Main, whose delayed reaction admission needs its paused looper advanced. */
    private fun advanceReactionQuietPeriod() {
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200L))
    }

    private fun openMenu(id: String) {
        composeRule
            .onNodeWithTag(messageBubbleRowTestTag(id))
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
    }

    private fun render() =
        pollMessage(closed = true).also { item ->
            retain(item)
            composeRule.setContent {
                WhiteNoiseTheme {
                    Surface(Modifier.fillMaxWidth()) { RealPollMessage(item, menuOpen.value) { menuOpen.value = it } }
                }
            }
        }
}
