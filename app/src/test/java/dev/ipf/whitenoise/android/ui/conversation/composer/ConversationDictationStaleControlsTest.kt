package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.DictationFollowUpFixture
import dev.ipf.whitenoise.android.audio.HeldSendEnd
import dev.ipf.whitenoise.android.audio.continueDictation
import dev.ipf.whitenoise.android.audio.deliverSlot
import dev.ipf.whitenoise.android.audio.firstSendMakesWayForBob
import dev.ipf.whitenoise.android.audio.heldSendFixture
import dev.ipf.whitenoise.android.audio.queueDictation
import dev.ipf.whitenoise.android.audio.validateAndDeliverTranscript
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The dictation commands act on the dictation they were painted for. A frame can stay on screen for a moment after the
 * session slot changed hands, and a tap on it must not reach the dictation that owns the commands by then.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w320dp-h640dp-mdpi")
class ConversationDictationStaleControlsTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Chat "group" has a Send under way and a finished recording behind it, and chat "bob" records in the slot, so the
     * controls show bob's commands.
     */
    private fun bobRecordsAheadOfASealedRecording(): DictationFollowUpFixture {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        assertTrue(controller.continueDictation())
        controller.send()
        fixture.platform.pendingAudio = false
        controller.validateAndDeliverTranscript(1L, fixture.target, "first")
        assertTrue(controller.queueDictation("account", "bob", null))
        assertEquals(3L, controller.state.sessionId)
        return fixture
    }

    /** Cancel on controls that still show chat "bob" does not discard the waiting recording that owns them now. */
    @Test
    fun cancelOnAnOlderFrameDoesNotDiscardTheRecordingThatOwnsTheControlsNow() {
        val fixture = bobRecordsAheadOfASealedRecording()
        val controller = fixture.controller
        val paintedState = controller.state
        val paintedFacts = controller.controlFacts
        composeRule.setContent {
            WhiteNoiseTheme { ConversationDictationCompactActions(paintedState, controller, facts = paintedFacts) }
        }
        composeRule.waitForIdle()
        // Bob's recording ends, the Send comes back, and the waiting recording owns Cancel, Paste and Send.
        controller.cancel()
        assertEquals(1L, controller.state.sessionId)

        composeRule.onNodeWithContentDescription("Cancel").performClick()

        assertTrue(fixture.platform.discarded.isEmpty())
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
    }

    /** Cancel on controls that show the dictation as it is acts on it. */
    @Test
    fun cancelOnTheCurrentFrameEndsTheRecordingItShows() {
        val fixture = bobRecordsAheadOfASealedRecording()
        val controller = fixture.controller
        composeRule.setContent {
            WhiteNoiseTheme { ConversationDictationCompactActions(controller.state, controller) }
        }

        composeRule.onNodeWithContentDescription("Cancel").performClick()

        assertEquals(1L, controller.state.sessionId)
        assertTrue(fixture.platform.discarded.isEmpty())
        assertEquals(listOf(2L), controller.followUp.queue.map { it.sessionId })
    }

    /**
     * Dismiss on a frame that still shows chat "bob"'s "Delivery not confirmed" warning does not clear the same warning
     * of the Send for chat "group", which came back to the slot after bob's warning was dismissed somewhere else.
     */
    @Test
    fun dismissOnAnOlderFrameDoesNotClearTheWarningOfASendThatCameBack() {
        val fixture = heldSendFixture()
        val controller = fixture.controller
        fixture.firstSendMakesWayForBob()
        fixture.endSend("group", HeldSendEnd.Unconfirmed)
        fixture.deliverSlot("second", HeldSendEnd.Unconfirmed)
        val paintedState = controller.state
        assertEquals("bob", (paintedState as? ConversationDictationState.Failed)?.target?.groupIdHex)
        val paintedFacts = controller.controlFacts
        composeRule.setContent {
            WhiteNoiseTheme { ConversationDictationCompactActions(paintedState, controller, facts = paintedFacts) }
        }
        composeRule.waitForIdle()
        // Bob's warning is dismissed from its notification, and the Send for "group" comes back with its own warning.
        controller.dismissFailure()
        val warning = controller.state as? ConversationDictationState.Failed
        assertEquals("group", warning?.target?.groupIdHex)
        assertEquals(ConversationDictationFailure.DeliveryUnknown, warning?.reason)

        composeRule.onNodeWithContentDescription("Dismiss").performClick()

        assertSame(warning, controller.state)
    }
}
