package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.GroupSystemEventProvenanceFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_REACTION_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.reactions.LocalReactionMotion
import dev.ipf.whitenoise.android.ui.conversation.reactions.REACTION_PILL_TEST_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Exercises the real timeline branch and shared native reaction mutation with a bounded fake transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class GroupSystemReactionsTest : GroupSystemReactionTestFixtures(Dispatchers.Unconfined) {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())
    private val menuOpen = mutableStateOf(false)
    private val readOnly = mutableStateOf(false)
    private val mountedItem = mutableStateOf<TimelineMessage?>(null)

    /** Native roster admission is identical to ordinary message reactions. */
    @Before fun bindRoster() = runTest { pollController.retryMembers() }

    /** Releases controller-owned coroutines after every test. */
    @After fun clearController() {
        pollController.onCleared()
    }

    /** An early-rejected quick choice cannot lend its old geometry to a later ordinary reaction. */
    @Test
    fun rejectedQuickDispatchDoesNotLeakOriginIntoLaterAcceptance() {
        val item = activity()
        retain(item)
        val owner = GroupSystemReactionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
        val motion = LocalReactionMotion()
        var blocked = true
        val origins = mutableListOf<Rect?>()
        val actions =
            GroupSystemRowActions(pollController, pollState, owner, { blocked }, { item }) { emoji, added, origin ->
                origins += origin
                motion.accept(emoji, added, origin)
            }
        motion.choose("👍", Rect(10f, 20f, 38f, 48f))
        actions.react("👍", motion.takeOrigin("👍"))
        assertNull(motion.takeOrigin("👍"))
        // Nothing is composed here, so Compose idling would wait out its root timeout; drain the main looper instead.
        settleMainLooper()
        assertTrue(origins.isEmpty())
        assertTrue(recordedCalls().none { it.first == "reactToMessage" })
        blocked = false
        actions.react("👍")
        settleMainLooper()
        composeRule.waitUntil(5_000) { origins.isNotEmpty() }
        assertEquals(listOf<Rect?>(null), origins)
        assertNull(motion.effect?.origin)
    }

    /** Semantic long press exposes only the activity's supported menu actions. */
    @Test fun accessibleMenuReactsOnNativeActivityTarget() {
        val item = render()
        openMenu()
        composeRule.onNodeWithText("Delete for me").assertExists()
        listOf("Reply", "Edit", "Copy", "Forward", "Share", "Save", "Info", "Delete for everyone").forEach {
            composeRule.onNodeWithText(it).assertDoesNotExist()
        }
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0").assertIsSelected()
        assertEquals(
            listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "👍"),
            recordedCalls().single { it.first == "reactToMessage" }.second.take(4),
        )
    }

    /** Full emoji selection retains the original native system-row identifier. */
    @Test fun fullPickerUsesOriginalActivityTarget() {
        val item = render()
        openMenu()
        composeRule.onNodeWithContentDescription("Open emoji picker").performClick()
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("😀").fetchSemanticsNodes().size == 1 }
        composeRule.onNodeWithText("😀").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        assertEquals(item.record.messageIdHex, recordedCalls().first { it.first == "reactToMessage" }.second[2])
    }

    /** A rejected native operation removes the optimistic pill. */
    @Test fun failureRollsBackOptimisticReaction() {
        val item = render()
        reactionFailure = IllegalStateException("rejected activity reaction")
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.waitUntil {
            shadowOf(Looper.getMainLooper()).idle()
            recordedCalls().any { it.first == "reactToMessage" } &&
                pollController.reactions[item.record.messageIdHex].isNullOrEmpty()
        }
    }

    /**
     * Rapid add/remove intent settles without publishing either mutation. The taps skip the menu: closing and
     * reopening it takes longer than the quiet period that joins them.
     */
    @Test fun duplicateTapsConvergeWithoutPublishing() {
        val item = activity()
        retain(item)
        val owner = GroupSystemReactionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
        val intents = mutableListOf<Boolean>()
        val actions =
            GroupSystemRowActions(pollController, pollState, owner, { false }, { item }) { _, added, _ ->
                intents += added
            }
        repeat(2) { actions.react("👍") }
        settleMainLooper()
        assertEquals(listOf(true, false), intents)
        assertTrue(pollController.reactions[item.record.messageIdHex].isNullOrEmpty())
        val mutations = setOf("reactToMessage", "unreactFromMessageMatching")
        assertTrue(recordedCalls().none { it.first in mutations })
    }

    /** Removal fences a queued reaction even while frame settlement preserves the old display snapshot. */
    @Test fun removedRetainedTargetCannotUsePreservedDisplaySnapshot() {
        val item = render()
        composeRule.runOnIdle { applyPage(requireNotNull(item.projected)) }
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.runOnIdle {
            val owner = GroupSystemReactionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
            assertTrue(pollController.timeline.any { it.record.messageIdHex == owner.messageId })
            pollController.removeProjectedRecord(owner.messageId)
            assertNull(pollController.retainedTimelineItem(owner.messageId))
            assertTrue(pollController.timeline.any { it.record.messageIdHex == owner.messageId })
            assertNull(currentGroupSystemReactionTarget(pollController, owner))
        }
        settle()
        composeRule.waitUntil { pollController.reactions[item.record.messageIdHex].isNullOrEmpty() }
        assertTrue(recordedCalls().none { it.first == "reactToMessage" })
    }

    /** Read-only history retains reactor details without a removal or quick-reaction action. */
    @Test fun readOnlyHistoryKeepsDetailsWithoutMutation() {
        val item = render()
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        stubPublishedReactionDetails(item, "👍")
        composeRule.runOnIdle { readOnly.value = true }
        composeRule
            .onNodeWithTag("$REACTION_PILL_TEST_TAG:0")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
            .performClick()
        awaitDetailsText("You")
        composeRule.onNodeWithText("Tap to remove").assertDoesNotExist()
        assertEquals(1, recordedCalls().count { it.first == "reactToMessage" })
        assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
    }

    /** A tap opens the reactor sheet, which keeps the own-reaction removal; the tap itself never mutates. */
    @Test fun chipTapOpensDetailsAndRemovesOwnReaction() {
        val item = render()
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        stubPublishedReactionDetails(item, "👍")
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0").performClick()
        awaitDetailsText("Tap to remove")
        settle()
        assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
        composeRule.onNodeWithText("Tap to remove").performClick()
        composeRule.onNodeWithText("Tap to remove").assertDoesNotExist()
        assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
        settle()
        assertMatchingRemoval(item)
    }

    /** Holding a chip opens the activity's emoji picker without the reactor sheet; only a pick mutates. */
    @Test fun chipHoldOpensPickerWithoutDetails() {
        val item = render()
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().any { it.first == "reactToMessage" } }
        stubPublishedReactionDetails(item, "👍")
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0").performTouchInput { longClick() }
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText("😀").fetchSemanticsNodes().size == 1 }
        settle()
        composeRule.onNodeWithText("Tap to remove").assertDoesNotExist()
        assertEquals(1, recordedCalls().count { it.first == "reactToMessage" })
        composeRule.onNodeWithText("😀").performClick()
        settle()
        composeRule.waitUntil { recordedCalls().count { it.first == "reactToMessage" } == 2 }
        assertEquals("😀", recordedCalls().last { it.first == "reactToMessage" }.second[3])
        assertTrue(recordedCalls().none { it.first == "unreactFromMessageMatching" })
    }

    /** Deleted and invalidated projections remove the reaction hit targets immediately. */
    @Test fun deletedAndInvalidatedActivityHaveNoReactionChips() {
        val item = render()
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        settle()
        composeRule.runOnIdle { mountedItem.value = item.copy(projected = item.projected!!.copy(deleted = true)) }
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0").assertDoesNotExist()
        composeRule.runOnIdle {
            mountedItem.value = item.copy(projected = item.projected!!.copy(invalidationStatus = "BeyondAppRetention"))
        }
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0").assertDoesNotExist()
    }

    /** Navigating away retires the controller before its queued intent can reach native code. */
    @Test fun closedControllerDiscardsQueuedReaction() {
        render()
        openMenu()
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.runOnIdle { pollController.onCleared() }
        settle()
        assertTrue(recordedCalls().none { it.first == "reactToMessage" })
    }

    /** Invite previews never acquire a writable activity target even with an authenticated projection. */
    @Test fun pendingConfirmationCannotReact() {
        val item = activity()
        val pending =
            ConversationController(
                appState = pollState,
                initialGroup = group().copy(pendingConfirmation = true),
                initialMemberSnapshot = memberSnapshot(),
            )
        try {
            pending.retainTimelineItemForTest(item)
            assertTrue(pending.group.pendingConfirmation)
            val owner = GroupSystemReactionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
            assertNull(currentGroupSystemReactionTarget(pending, owner))
        } finally {
            pending.onCleared()
        }
    }

    /** Native actor/provenance/deletion gates reject unsafe or no-longer-addressable activity rows. */
    @Test fun invalidActivityAndStaleOwnersCannotReact() {
        val item = activity()
        val owner = GroupSystemReactionOwner("personal", item.record.groupIdHex, item.record.messageIdHex)
        val projected = checkNotNull(item.projected)
        val memberAuthored = projected.groupSystem!!.copy(provenance = GroupSystemEventProvenanceFfi.MEMBER_AUTHORED)
        assertTrue(groupSystemReactionEligible(item, owner))
        listOf(
            item.copy(projected = null),
            item.copy(projected = projected.copy(groupSystem = memberAuthored)),
            item.copy(projected = projected.copy(deleted = true)),
            item.copy(projected = projected.copy(invalidationStatus = "BeyondAppRetention")),
            item.copy(projected = projected.copy(groupSystem = null)),
            item.copy(projected = projected.copy(groupSystem = projected.groupSystem!!.copy(actorAccountIdHex = null))),
            item.copy(record = item.record.copy(direction = "received")),
        ).forEach { assertFalse(groupSystemReactionEligible(it, owner)) }
        retain(item)
        assertNull(currentGroupSystemReactionTarget(pollController, owner.copy(accountRef = "other")))
        assertNull(currentGroupSystemReactionTarget(pollController, owner.copy(groupId = "other")))
        pollController.onCleared()
        assertNull(currentGroupSystemReactionTarget(pollController, owner))
    }

    /** Renders a native authenticated activity, using TimelineRow's actual dispatch. */
    private fun render(): TimelineMessage =
        activity().also { item ->
            retain(item)
            mountedItem.value = item
            composeRule.setContent {
                WhiteNoiseTheme {
                    Surface(Modifier.fillMaxWidth()) {
                        RealPollMessage(mountedItem.value!!, menuOpen.value, readOnly.value) { menuOpen.value = it }
                    }
                }
            }
        }

    /** Waits for the exact-message read and its Android Main continuation to render the reactor row. */
    private fun awaitDetailsText(text: String) {
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().size == 1
        }
    }

    /** The details action retracts the emoji on the original group activity. */
    private fun assertMatchingRemoval(item: TimelineMessage) {
        composeRule.waitUntil { recordedCalls().any { it.first == "unreactFromMessageMatching" } }
        assertEquals(
            listOf("personal", item.record.groupIdHex, item.record.messageIdHex, "👍"),
            recordedCalls().single { it.first == "unreactFromMessageMatching" }.second.take(4),
        )
    }

    /** TalkBack/keyboard invoke the same semantic long press as touch. */
    private fun openMenu() {
        composeRule
            .onNodeWithText("Alice changed the group avatar")
            .performSemanticsAction(SemanticsActions.OnLongClick) { it() }
    }

    /** Advances the shared reaction conflator's debounce on Android Main. */
    private fun settle() {
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }

    /** Runs main-looper work, including the 200 ms mutation retry window, for tests that compose nothing. */
    private fun settleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
    }
}
