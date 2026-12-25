package dev.ipf.whitenoise.android.ui.conversation.composer

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelHeldSend
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationTrust
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
    private val previewReady = mutableStateOf(true)
    private val recipientsReady = mutableStateOf(true)
    private val sent = mutableListOf<String>()
    private val composer = Any()
    private val firstChoice =
        AgentModelChange(AgentRequestTarget("row-a", "agent-a", true), "session-a", "gpt-5.1", "a")
    private val currentChoice = firstChoice.copy(value = "o3")
    private val target = mutableStateOf("agent-a")
    private val choice = mutableStateOf(firstChoice)
    private val otherChoice = mutableStateOf<AgentModelChange?>(null)
    private var reply = "reply-a"
    private var attachment = "attachment-a"

    @Test
    fun usingTheCurrentModelKeepsAnUnsubmittedDraft() {
        showComposer()
        release()

        assertEquals("the person never pressed Send", emptyList<String>(), sent)
        assertEquals(0L, held.releases)
    }

    @Test
    fun releaseSendsTheDraftSendHeldOnce() {
        showComposer()
        composeRule.runOnIdle { assertNull(check().submission("hello")) }
        assertEquals(emptyList<String>(), sent)

        release()
        assertEquals(listOf("hello"), sent)
        assertEquals(1L, held.releases)

        release()
        assertEquals(listOf("hello"), sent)
        assertEquals(1L, held.releases)
    }

    /** Holds the released prompt until the recipient preview is current. */
    @Test
    fun aReleasedDraftWaitsForItsRecipientPreview() {
        showComposer()
        composeRule.runOnIdle {
            assertNull(check().submission("hello"))
            recipientsReady.value = false
        }
        release()
        assertEquals(emptyList<String>(), sent)

        composeRule.runOnIdle { recipientsReady.value = true }
        composeRule.waitForIdle()
        assertEquals(listOf("hello"), sent)
    }

    /**
     * A draft released while the gate still blocks it, such as during the agent's running turn, is sent once the gate
     * allows it, so a recovery labelled "Send with" still sends it.
     */
    @Test
    fun aDraftReleasedWhileTheGateBlocksSendsOnceItAllows() {
        showComposer()
        composeRule.runOnIdle { assertNull(check().submission("hello")) }
        composeRule.runOnIdle {
            held.release(firstChoice, currentChoice)
            choice.value = currentChoice
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), sent)

        composeRule.runOnIdle { allowed.value = true }
        composeRule.waitForIdle()
        assertEquals(listOf("hello"), sent)
    }

    /** A draft edited after Send was held is not the held draft, so it stays for the person to send. */
    @Test
    fun anEditedDraftStaysUnsent() {
        showComposer()
        composeRule.runOnIdle { check().submission("hello") }
        composeRule.runOnIdle {
            draft.value = "hello again"
            allowed.value = true
        }
        release()
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun switchingTargetsDoesNotReleaseTheDraftToTheNewAgent() {
        showComposer()
        composeRule.runOnIdle {
            assertNull(check().submission("hello"))
            target.value = "agent-b"
        }
        release()

        assertEquals(emptyList<String>(), sent)
        assertEquals(0L, held.releases)
    }

    @Test
    fun changingReplyOrReplacingAttachmentKeepsTheDraftUnsent() {
        showComposer()
        composeRule.runOnIdle {
            assertNull(check().submission("hello"))
            reply = "reply-b"
        }
        release()
        assertEquals(emptyList<String>(), sent)

        composeRule.runOnIdle {
            allowed.value = false
            choice.value = firstChoice
            assertNull(check().submission("hello"))
            attachment = "attachment-b"
        }
        release()
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun anotherModelRequestCannotReleaseTheDraft() {
        showComposer()
        composeRule.runOnIdle {
            assertNull(check().submission("hello"))
            val newerChoice = firstChoice.copy(token = "newer-request")
            choice.value = newerChoice.copy(value = currentChoice.value)
            allowed.value = true
            held.release(newerChoice, choice.value)
        }
        composeRule.waitForIdle()

        assertEquals(emptyList<String>(), sent)
        assertEquals(0L, held.releases)
    }

    /** A Send that the check lets go is not held. */
    @Test
    fun anAllowedSendIsNotHeld() {
        allowed.value = true
        assertNotNull(check().submission("hello"))
        held.release(firstChoice, currentChoice)
        assertEquals(0L, held.releases)
    }

    /** A composer that opens after a release does not send the draft released before it was there. */
    @Test
    fun aComposerOpenedAfterTheReleaseSendsNothing() {
        assertNull(check().submission("hello"))
        held.release(firstChoice, currentChoice)
        choice.value = currentChoice
        allowed.value = true
        showComposer()
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), sent)
    }

    /** The keyboard can send a newly committed word before the model preview recomposes. */
    @Test
    fun nativeRefusalHoldsKeyboardContentAndOriginalModel() {
        showComposer()
        composeRule.runOnIdle {
            val beforeCommit = check()
            previewReady.value = false
            draft.value = "hello world"
            val submitted = requireNotNull(beforeCommit.submission(draft.value))
            requireNotNull(submitted.onHeld)(AgentModelPromptChoices(setOf(target.value), listOf(firstChoice)))
        }
        release()
        assertEquals(emptyList<String>(), sent)

        composeRule.runOnIdle { previewReady.value = true }
        composeRule.waitForIdle()
        assertEquals(listOf("hello world"), sent)
    }

    /** The first recovery leaves a two-recipient Send in place while the other choice still blocks it. */
    @Test
    fun bothRecipientsCanRecoverBeforeTheSameSendResumes() {
        val second = firstChoice.copy(target = AgentRequestTarget("row-b", "agent-b", true), token = "b")
        val replacement = second.copy(value = "current-b")
        otherChoice.value = second
        showComposer()
        composeRule.runOnIdle {
            assertNull(check().submission("hello"))
            choice.value = currentChoice
            held.release(firstChoice, currentChoice)
        }
        assertEquals(emptyList<String>(), sent)

        composeRule.runOnIdle {
            otherChoice.value = replacement
            allowed.value = true
            held.release(second, replacement)
        }
        composeRule.waitForIdle()
        assertEquals(listOf("hello"), sent)
    }

    /**
     * The recovery may say it sends only while a Send is held for this exact choice and the draft still owns it, and a
     * label reading it updates as soon as Send is held.
     */
    @Test
    fun recoverySaysItSendsOnlyWhileTheUnchangedDraftIsHeld() {
        var label = ""
        composeRule.setContent {
            check().SendReleasedDraft(draft.value, { true }) {}
            label = if (held.sends(firstChoice, composer, draftChoices())) "send" else "use"
        }
        composeRule.runOnIdle { assertEquals("use", label) }

        composeRule.runOnIdle { assertNull(check().submission("hello")) }
        composeRule.runOnIdle { assertEquals("send", label) }
        val newerRequest = firstChoice.copy(token = "newer-request")
        assertFalse("another request owns no held Send", held.sends(newerRequest, composer, draftChoices()))

        reply = "reply-b"
        assertFalse("a changed reply needs a new Send", held.sends(firstChoice, composer, draftChoices()))
        reply = "reply-a"
        assertTrue(held.sends(firstChoice, composer, draftChoices()))

        held.release(firstChoice, currentChoice)
        val waiting = held.sends(firstChoice, composer, draftChoices())
        assertFalse("a released Send is no longer waiting on this choice", waiting)
        held.hold(null)
        composeRule.runOnIdle { assertEquals("use", label) }
    }

    /** After one recipient recovers, the same held Send still waits on the other choice, so its recovery sends. */
    @Test
    fun theSecondRecipientsRecoveryStillSendsAfterTheFirstRecovered() {
        val second = firstChoice.copy(target = AgentRequestTarget("row-b", "agent-b", true), token = "b")
        otherChoice.value = second
        showComposer()
        assertNull(check().submission("hello"))
        assertTrue(held.sends(firstChoice, composer, draftChoices()))
        assertTrue(held.sends(second, composer, draftChoices()))

        held.release(firstChoice, currentChoice)
        choice.value = currentChoice
        assertFalse(held.sends(firstChoice, composer, draftChoices()))
        assertTrue(held.sends(second, composer, draftChoices()))
    }

    /**
     * Turning translation off or changing its language after the hold changes the text Send would go out with, though
     * the draft itself is unchanged. The release would not send it, so the label says "Use" too.
     */
    @Test
    fun aChangedOutgoingTextMakesTheRecoveryOnlyAccept() {
        var label = ""
        composeRule.setContent {
            val check = check()
            check.SendReleasedDraft(draft.value, { true }) { released ->
                check.submission(released.outgoing, released)?.let { sent += it.text }
            }
            label = if (held.sends(firstChoice, composer, draftChoices())) "send" else "use"
        }
        composeRule.runOnIdle { assertNull(check().submission("hello")) }
        composeRule.runOnIdle { assertEquals("send", label) }

        composeRule.runOnIdle { draft.value = "hola" }
        composeRule.runOnIdle { assertEquals("use", label) }
        assertFalse("another composer never sends this draft", held.sends(firstChoice, Any(), draftChoices()))
        release()
        assertEquals(emptyList<String>(), sent)
    }

    /**
     * Switching the translation language leaves nothing to send until the new translation is ready, even when the old
     * one read the same as the draft. Send would refuse the draft, so the label says "Use" and a release sends nothing.
     */
    @Test
    fun aPendingTranslationMakesTheRecoveryOnlyAccept() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val nextLanguage = CompletableDeferred<Unit>()
        val translation = sameTextTranslation(scope) { if (it == "fr") nextLanguage.await() }
        val textState = ComposerTextState(TextFieldValue("hello"))
        var label = ""
        composeRule.setContent {
            val holder = remember { ComposerModelSendHolder() }
            ComposerModelSendObserver({ check() }, null, textState, translation, holder) { released ->
                check().submission(released.outgoing, released)?.let { sent += it.text }
            }
            label = if (held.sends(firstChoice, composer, draftChoices())) "send" else "use"
        }
        composeRule.runOnIdle { translation.update("hello") }
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.runOnIdle { assertNull(check().submission("hello")) }
        composeRule.runOnIdle { assertEquals("send", label) }

        composeRule.runOnIdle {
            translation.selectTarget("fr")
            translation.update("hello")
        }
        composeRule.runOnIdle { assertEquals("use", label) }
        release()
        assertEquals(emptyList<String>(), sent)
        nextLanguage.complete(Unit)
        scope.cancel()
    }

    /** A slow model refusal cannot replace a newer Send that already holds another prompt. */
    @Test
    fun lateRefusalDoesNotReplaceNewerSend() {
        showComposer()
        composeRule.runOnIdle {
            val older = requireNotNull(check().submission("hello world"))
            assertNull(check().submission("hello"))
            requireNotNull(older.onHeld)(AgentModelPromptChoices(setOf(target.value), listOf(firstChoice)))
        }
        release()
        assertEquals(listOf("hello"), sent)
    }

    /** Translate mode into German whose engine returns the text unchanged, after [beforeResult] for each target. */
    private fun sameTextTranslation(
        scope: CoroutineScope,
        beforeResult: suspend (String) -> Unit,
    ): ComposerTranslationState {
        val engine =
            object : TranslationEngine {
                override val identity = TranslationEngineIdentity("local", "verified", 1)
                override val trust = TranslationTrust.LOCAL

                /** Waits on the test for [target], then returns [text] as its own translation. */
                override suspend fun translate(
                    text: String,
                    source: String,
                    target: String,
                ): String {
                    beforeResult(target)
                    return text
                }
            }
        return ComposerTranslationState(scope, { engine }, { true }, "de", settleMillis = 0L).also { it.toggle() }
    }

    /** The recipients and model choices the draft has now. */
    private fun draftChoices(): AgentModelPromptChoices {
        val models = listOfNotNull(choice.value, otherChoice.value)
        return AgentModelPromptChoices(setOf(target.value), models)
    }

    private fun check() =
        ComposerModelSendCheck(
            outgoing = draft.value,
            allowed = allowed.value,
            held = held,
            composer = composer,
            readChoices = {
                if (previewReady.value) {
                    AgentModelPromptChoices(setOf(target.value), listOfNotNull(choice.value, otherChoice.value))
                } else {
                    null
                }
            },
            captureOwner = {
                val destination = target.value
                val replyAtSend = reply
                val attachmentAtSend = attachment
                val ownsSend = { target.value == destination && reply == replyAtSend && attachment == attachmentAtSend }
                ownsSend
            },
        )

    /** A composer that sends through the model check, as the composer's Send does. */
    private fun showComposer() {
        composeRule.setContent {
            val check = check()
            check.SendReleasedDraft(draft.value, { recipientsReady.value }) { released ->
                check.submission(released.outgoing, released)?.let { sent += it.text }
            }
        }
        composeRule.waitForIdle()
    }

    private fun release() {
        composeRule.runOnIdle {
            held.release(firstChoice, currentChoice)
            choice.value = currentChoice
            allowed.value = true
        }
        composeRule.waitForIdle()
    }
}
