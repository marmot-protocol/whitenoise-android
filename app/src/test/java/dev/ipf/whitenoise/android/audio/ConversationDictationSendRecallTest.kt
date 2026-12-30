package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Paste and Cancel own the transcript after Send until the message is actually handed over (#5926). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationSendRecallTest : ConversationDictationControllerHarness() {
    /** A Send that is still being prepared leaves both ways out open. */
    @Test
    fun aPreparedSendKeepsPasteAndCancelAvailable() =
        runTest {
            val send = HeldSend()
            val fixture = sendDictation(send)

            assertTrue(fixture.controller.completionActionsEnabled)
            assertFalse(fixture.controller.deliveryInProgress)
            assertEquals(
                ConversationDictationDeliveryMode.SendOnFinish,
                fixture.controller.processingDeliveryMode,
            )
            send.release()
            advanceUntilIdle()
        }

    /** Paste before the handover puts the transcript where Paste always would, and nothing is sent. */
    @Test
    fun pasteBeforeTheHandoverInsertsTheTranscriptAndSendsNothing() =
        runTest {
            for (reserves in listOf(false, true)) {
                val send = HeldSend(reserves = reserves)
                val fixture = sendDictation(send, draft = TextFieldValue("Hello friend", TextRange(5)))

                fixture.controller.paste()
                assertEquals("Hello dictated friend", fixture.drafts.getValue(key()).text)
                send.release()
                advanceUntilIdle()

                assertEquals(emptyList<String>(), send.handedOver)
                assertEquals("Hello dictated friend", fixture.drafts.getValue(key()).text)
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            }
        }

    /** Cancel before the handover drops the transcript only; the draft Send was given is back as it was. */
    @Test
    fun cancelBeforeTheHandoverKeepsTheDraftAndSendsNothing() =
        runTest {
            for (reserves in listOf(false, true)) {
                val send = HeldSend(reserves = reserves)
                val draft = TextFieldValue("Hello friend", TextRange(5))
                val fixture = sendDictation(send, draft)

                fixture.controller.cancel()
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
                send.release()
                advanceUntilIdle()

                assertEquals(emptyList<String>(), send.handedOver)
                assertEquals(draft, fixture.drafts.getValue(key()))
            }
        }

    /** Outgoing translation never leaks into a pasted transcript, finished or not. */
    @Test
    fun pasteWhileTheTranslationIsPreparedInsertsTheOriginalText() =
        runTest {
            for (translationFinished in listOf(false, true)) {
                val translated = CompletableDeferred<String?>()
                val send = HeldSend()
                val fixture = sendTranslatedDictation(send, translated)
                if (translationFinished) {
                    translated.complete("Borrador dictado")
                    runCurrent()
                }

                fixture.controller.paste()
                translated.complete("Borrador dictado")
                send.release()
                advanceUntilIdle()

                assertEquals(emptyList<String>(), send.handedOver)
                assertEquals("Draft dictated", fixture.drafts.getValue(key()).text)
            }
        }

    /** Cancel while a translation is prepared drops both texts. */
    @Test
    fun cancelWhileTheTranslationIsPreparedKeepsOnlyTheDraft() =
        runTest {
            val translated = CompletableDeferred<String?>()
            val send = HeldSend(held = false)
            val fixture = sendTranslatedDictation(send, translated)

            fixture.controller.cancel()
            translated.complete("Borrador dictado")
            advanceUntilIdle()

            assertEquals(emptyList<String>(), send.handedOver)
            assertEquals("Draft", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** The next message, typed while the send waits, survives beside whatever is taken back. */
    @Test
    fun textTypedAfterTheDraftWasReservedIsNeverOverwritten() =
        runTest {
            val pasted = sendDictation(HeldSend(reserves = true), TextFieldValue("Hello friend", TextRange(5)))
            pasted.edit(key(), TextFieldValue("Next"))
            pasted.controller.paste()
            assertEquals("Next Hello dictated friend", pasted.drafts.getValue(key()).text)

            val cancelled = sendDictation(HeldSend(reserves = true), TextFieldValue("Hello friend", TextRange(5)))
            cancelled.edit(key(), TextFieldValue("Next"))
            cancelled.controller.cancel()
            assertEquals("Next Hello friend", cancelled.drafts.getValue(key()).text)
            assertTrue(cancelled.controller.state is ConversationDictationState.Idle)

            val emptyDraft = sendDictation(HeldSend(reserves = true), TextFieldValue(""))
            emptyDraft.edit(key(), TextFieldValue("Next"))
            emptyDraft.controller.cancel()
            assertEquals("Next", emptyDraft.drafts.getValue(key()).text)
        }

    /** A composer that stayed open still shows the captured text, so typing into it needs no second copy. */
    @Test
    fun typingIntoTheOpenComposerDoesNotDuplicateTheCapturedDraft() =
        runTest {
            val pasted = sendDictation(HeldSend(reserves = true), TextFieldValue("Hello friend", TextRange(5)))
            pasted.edit(key(), TextFieldValue("Hello friend!"))
            pasted.controller.paste()
            assertEquals("Hello dictated friend!", pasted.drafts.getValue(key()).text)

            val cancelled = sendDictation(HeldSend(reserves = true), TextFieldValue("Hello friend", TextRange(5)))
            cancelled.edit(key(), TextFieldValue("Hello friend!"))
            cancelled.controller.cancel()
            assertEquals("Hello friend!", cancelled.drafts.getValue(key()).text)
        }

    /** A notification tap behind App Lock cannot write the draft yet, so the text waits for the unlock. */
    @Test
    fun takingASendBackWhileTheAppIsLockedRestoresTheTextAfterUnlock() =
        runTest {
            for (paste in listOf(true, false)) {
                var locked = false
                val send = HeldSend(reserves = true)
                val fixture =
                    sendDictation(send, TextFieldValue("Hello friend", TextRange(5)), appLocked = { locked })
                locked = true
                if (paste) fixture.controller.paste() else fixture.controller.cancel()
                send.release()
                advanceUntilIdle()
                val waiting = fixture.controller.state as ConversationDictationState.Failed
                assertEquals(ConversationDictationFailure.DraftWriteDeferred, waiting.reason)

                locked = false
                fixture.controller.onAppForegrounded()

                val expected = if (paste) "Hello dictated friend" else "Hello friend"
                assertEquals(expected, fixture.drafts.getValue(key()).text)
                assertTrue(fixture.controller.state is ConversationDictationState.Idle)
                assertEquals(emptyList<String>(), send.handedOver)
            }
        }

    /** A second Send tap, or Done, changes nothing about the send already being prepared. */
    @Test
    fun repeatedCompletionTapsDoNotRepeatOrRedirectThePreparedSend() =
        runTest {
            val send = HeldSend()
            val fixture = sendDictation(send)

            fixture.controller.send()
            fixture.controller.stop()
            send.release()
            advanceUntilIdle()

            assertEquals(listOf("Draft dictated"), send.handedOver)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** From the handover on, a late Paste or Cancel loses the race and the message is sent exactly once. */
    @Test
    fun tapsAtOrAfterTheHandoverLeaveExactlyOneSentMessage() =
        runTest {
            val finish = CompletableDeferred<Unit>()
            val send = HeldSend(held = false, reserves = true) { finish.await() }
            val fixture = sendDictation(send)

            assertTrue(fixture.controller.deliveryInProgress)
            assertFalse(fixture.controller.completionActionsEnabled)
            fixture.controller.paste()
            fixture.controller.cancel()
            finish.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("Draft dictated"), send.handedOver)
            assertEquals("", fixture.drafts.getValue(key()).text)
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** A send that never reached its handover in time is not uncertain, and its late attempt sends nothing. */
    @Test
    fun expiryBeforeTheHandoverRestoresTheTextAndBlocksTheLateSend() =
        runTest {
            val send = HeldSend(reserves = true)
            val fixture = sendDictation(send, TextFieldValue("Hello friend", TextRange(5)))
            val late = requireNotNull(send.request)

            advanceTimeBy(ConversationDictationController.PROCESSING_TIMEOUT_MILLIS + 1L)
            runCurrent()

            assertEquals("Hello dictated friend", fixture.drafts.getValue(key()).text)
            assertFalse(late.reserveDispatch())
            assertFalse(late.beginDispatch())
            assertFalse(fixture.controller.deliveryInProgress)
            assertEquals("Hello dictated friend", fixture.drafts.getValue(key()).text)
        }

    /** Losing the service once the send holds the draft leaves the send running, as it did before. */
    @Test
    fun involuntaryTeardownLeavesAReservedSendAlone() =
        runTest {
            val send = HeldSend(reserves = true)
            val fixture = sendDictation(send)
            val token = requireNotNull(fixture.controller.notificationSessionToken)

            fixture.controller.onDurableServiceDestroyed(token)
            fixture.controller.interruptForAudioFocusLoss()
            send.release()
            advanceUntilIdle()

            assertEquals(listOf("Draft dictated"), send.handedOver)
            assertEquals("", fixture.drafts.getValue(key()).text)
        }

    /** Starts a dictation, taps Send and leaves [send] to decide how far the delivery gets. */
    private fun TestScope.sendDictation(
        send: HeldSend,
        draft: TextFieldValue = TextFieldValue("Draft", TextRange(5)),
        appLocked: () -> Boolean = { false },
    ): Fixture {
        val fixture =
            fixture(
                draft = draft,
                targetValidationScope = this,
                appLocked = appLocked,
                sendTranscriptIfOriginUnchanged = send::send,
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()))
        fixture.controller.send()
        fixture.platform.listener.onResult("dictated")
        runCurrent()
        return fixture
    }

    /** Sends a dictation whose outgoing translation finishes only with [translated]. */
    private fun TestScope.sendTranslatedDictation(
        send: HeldSend,
        translated: CompletableDeferred<String?>,
    ): Fixture {
        val choice = ConversationDictationTranslationChoice("es")
        val fixture =
            fixture(
                draft = TextFieldValue("Draft", TextRange(5)),
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = send::send,
                detachedTranslation = { _, _ ->
                    ConversationDictationTranslation(choice, { 1L }, { translated.await() })
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.drafts.getValue(key()), outgoingTranslation = choice)
        fixture.controller.send()
        fixture.platform.listener.onResult("dictated")
        runCurrent()
        return fixture
    }

    /** A delivery that waits, as for an earlier message or the group lock, before it can be handed over. */
    private class HeldSend(
        held: Boolean = true,
        private val reserves: Boolean = false,
        private val onHandedOver: suspend () -> Unit = {},
    ) {
        private val gate = CompletableDeferred<Unit>().apply { if (!held) complete(Unit) }
        val handedOver = mutableListOf<String>()
        var request: ConversationDictationSendRequest? = null
            private set

        /** Waits for [release], then hands the message over only while the dictation still allows it. */
        suspend fun send(request: ConversationDictationSendRequest): Boolean {
            this.request = request
            if (reserves && !request.reserveDispatch()) return false
            gate.await()
            return request.beginDispatch().also { handed ->
                if (handed) {
                    handedOver += request.payload
                    onHandedOver()
                }
            }
        }

        /** Lets the held delivery reach its handover. */
        fun release() {
            gate.complete(Unit)
        }
    }
}
