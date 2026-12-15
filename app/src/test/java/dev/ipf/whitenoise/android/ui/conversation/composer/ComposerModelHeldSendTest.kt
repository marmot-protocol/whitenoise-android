package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Choosing the agent's current model sends the draft only when Send was held for that exact draft. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerModelHeldSendTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val held = AgentModelHeldSend()
    private val draft = mutableStateOf("hello")
    private val allowed = mutableStateOf(false)
    private val sent = mutableListOf<String>()

    /** A held Send goes out once on release; a draft never sent stays put. */
    @Test
    fun releaseSendsTheDraftSendHeldOnce() {
        showComposer()
        release()
        assertEquals("the person never pressed Send", emptyList<String>(), sent)

        composeRule.runOnIdle { assertTrue(check().blocks("hello", hasAttachments = false)) }
        composeRule.runOnIdle { allowed.value = true }
        release()
        assertEquals(listOf("hello"), sent)

        release()
        assertEquals(listOf("hello"), sent)
    }

    /** A draft edited after Send was held is not the held draft, so it stays for the person to send. */
    @Test
    fun anEditedDraftStaysUnsent() {
        showComposer()
        composeRule.runOnIdle { check().blocks("hello", hasAttachments = false) }
        composeRule.runOnIdle {
            draft.value = "hello again"
            allowed.value = true
        }
        release()
        assertEquals(emptyList<String>(), sent)
    }

    /** A Send that the check lets go is not held. */
    @Test
    fun anAllowedSendIsNotHeld() {
        allowed.value = true
        assertFalse(check().blocks("hello", hasAttachments = false))
        assertNull(held.take())
    }

    /** A composer that opens after a release does not send the draft released before it was there. */
    @Test
    fun aComposerOpenedAfterTheReleaseSendsNothing() {
        held.hold("hello")
        held.release()
        allowed.value = true
        showComposer()
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), sent)
    }

    private fun check() = ComposerModelSendCheck(draft.value, allowed.value, held)

    /** A composer that sends through the model check, as the composer's Send does. */
    private fun showComposer() {
        composeRule.setContent {
            val check = ComposerModelSendCheck(draft.value, allowed.value, held)
            check.SendReleasedDraft { if (!check.blocks(draft.value, hasAttachments = false)) sent += draft.value }
        }
        composeRule.waitForIdle()
    }

    private fun release() {
        composeRule.runOnIdle { held.release() }
        composeRule.waitForIdle()
    }
}
