package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.DictationForegroundTestPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Drives the real send path to every place it can wait, and takes the dictation back there (#5926). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DictationSendHandoverTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Paste and Cancel win over a send that waits for its recipient, an earlier message or the group lock. */
    @Test
    fun aWaitingDetachedSendCanBePastedOrCancelledAndSendsNothing() =
        runBlocking {
            for (wait in SendWait.entries) {
                for (paste in listOf(true, false)) {
                    val fixture = fixture(attachConversationController = false)
                    val release = hold(fixture, wait)
                    val dictation = sendDictation(fixture)
                    awaitUntil("$wait holds the send") { release.reached() }
                    settle()

                    assertTrue("$wait", dictation.completionActionsEnabled)
                    assertFalse("$wait", dictation.deliveryInProgress)
                    if (paste) dictation.paste() else dictation.cancel()
                    release.open()
                    settle()

                    assertEquals("$wait", 0, fixture.calls.tokenSend.get())
                    val expected = if (paste) "Hello dictated friend" else "Hello friend"
                    assertEquals("$wait", expected, fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                    assertTrue("$wait", dictation.state is ConversationDictationState.Idle)
                }
            }
        }

    /** The first MDK send call ends the choice: taps during it change nothing and one message goes out. */
    @Test
    fun theFirstNativeSendCallTurnsPasteAndCancelOff() =
        runBlocking {
            for (wait in SendWait.entries) {
                val fixture = fixture(attachConversationController = false)
                val calling = CountDownLatch(1)
                val answer = CountDownLatch(1)
                fixture.calls.onTokenSendAttempt = {
                    calling.countDown()
                    assertTrue(answer.await(WAIT_MS, TimeUnit.MILLISECONDS))
                }
                val release = hold(fixture, wait)
                val dictation = sendDictation(fixture)
                awaitUntil("$wait holds the send") { release.reached() }
                release.open()
                awaitUntil("$wait reaches MDK") { calling.count == 0L }

                assertTrue("$wait", dictation.deliveryInProgress)
                assertFalse("$wait", dictation.completionActionsEnabled)
                dictation.paste()
                dictation.cancel()
                answer.countDown()
                awaitUntil("$wait completes") { dictation.state is ConversationDictationState.Idle }

                assertEquals("$wait", 1, fixture.calls.send.get())
                assertTrue("$wait", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            }
        }

    /** MDK may already own a message whose first attempt failed, so its retry keeps Paste and Cancel off. */
    @Test
    fun aTemporaryNativeFailureKeepsPasteAndCancelOffDuringTheRetry() =
        runBlocking {
            val fixture = fixture(attachConversationController = false)
            fixture.calls.tokenSendTransportFailures = 1
            val dictation = sendDictation(fixture)
            awaitUntil("the first attempt fails") { fixture.calls.localSendStatusReads.get() == 1 }
            settle()

            assertEquals("the retry has not started", 1, fixture.calls.tokenSend.get())
            assertTrue(dictation.deliveryInProgress)
            assertFalse(dictation.completionActionsEnabled)
            dictation.paste()
            dictation.cancel()
            awaitUntil("the retry is accepted") { dictation.state is ConversationDictationState.Idle }

            assertEquals(1, fixture.calls.send.get())
            val tokens = fixture.calls.sendTokens.toSet()
            assertEquals("both attempts carry one token", 1, tokens.size)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    /** In the open chat the handover is the frame the pending message appears, which also ends the dictation. */
    @Test
    fun theOpenChatHandsOverWithItsPendingMessage() =
        runBlocking {
            val fixture = fixture()
            val dictation = sendDictation(fixture)
            awaitUntil("the message is pending") { dictation.state is ConversationDictationState.Idle }

            assertEquals(1, fixture.conversationController.timeline.size)
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            dictation.paste()
            dictation.cancel()
            awaitUntil("the message is accepted") { fixture.calls.send.get() == 1 }
            assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    /** The composer's own send asks the draft's owner last, and a refusal leaves the chat untouched. */
    @Test
    fun aRefusedHandoverPublishesNoPendingMessage() =
        runBlocking {
            val fixture = fixture()
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            fixture.conversationController.replyingTo = timelineAppMessage(CONFIRMED_REPLY_MESSAGE_ID)

            assertFalse(
                fixture.appState.sendConversationText(
                    fixture.conversationController,
                    "typed spoken",
                    claimHandover = { false },
                ),
            )

            assertEquals(0, fixture.conversationController.timeline.size)
            assertEquals(0, fixture.calls.send.get())
            assertEquals(
                CONFIRMED_REPLY_MESSAGE_ID,
                fixture.conversationController.replyingTo?.messageIdHex,
            )
            assertEquals("typed", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    private enum class SendWait { RecipientLookup, EarlierMessage, GroupLock }

    /** Something the send waits for: whether the send is up to it, and how to let it through. */
    private class Held(
        val reached: () -> Boolean,
        val open: () -> Unit,
    )

    /** Makes the next send of this chat wait at [wait]. */
    private suspend fun CoroutineScope.hold(
        fixture: LifecycleFixture,
        wait: SendWait,
    ): Held {
        val app = fixture.appState
        return when (wait) {
            SendWait.RecipientLookup -> {
                val lookup = CountDownLatch(1)
                val open = CountDownLatch(1)
                app.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
                app.profiles.npubs.put(PEER_ID, "npub1peer")
                app.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, PEER_ID)
                fixture.calls.onChatListRow = {
                    lookup.countDown()
                    assertTrue(open.await(WAIT_MS, TimeUnit.MILLISECONDS))
                }
                Held({ lookup.count == 0L }, open::countDown)
            }
            SendWait.EarlierMessage ->
                holdLock { block -> app.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) { block() } }
            SendWait.GroupLock -> holdLock { block -> app.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { block() } }
        }
    }

    /** Occupies one of the send path's own locks until the test lets the send through. */
    private suspend fun CoroutineScope.holdLock(locked: suspend (suspend () -> Unit) -> Unit): Held {
        val held = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        launch {
            locked {
                held.complete(Unit)
                open.await()
            }
        }
        held.await()
        return Held({ true }) { open.complete(Unit) }
    }

    /** Dictates into "Hello friend" through the production send path and taps Send. */
    private fun CoroutineScope.sendDictation(fixture: LifecycleFixture): ConversationDictationController {
        val app = fixture.appState
        val draft = TextFieldValue("Hello friend", TextRange(5))
        app.setDraft(ACCOUNT_REF, GROUP_ID, draft)
        val platform = DictationForegroundTestPlatform()
        val dictation =
            ConversationDictationController(
                platform = platform,
                readDraft = { account, group ->
                    ConversationDictationDraftSnapshot(
                        app.draftStore.getDraft(account, group)?.textFieldValue ?: TextFieldValue(""),
                        app.composerDraftGeneration(account, group),
                    )
                },
                writeDraft = app.composerDraftExpansionBridge::writeDraftIfCurrent,
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                targetValidationScope = this,
                sendTranscriptIfOriginUnchanged = app::sendDictationTranscriptIfOriginUnchanged,
            )
        dictation.requestStart(ACCOUNT_REF, GROUP_ID, draft)
        dictation.send()
        platform.listener.onResult("dictated")
        return dictation
    }

    /** Lets everything the send can still do without outside help happen. */
    private suspend fun settle() {
        repeat(SETTLE_TURNS) {
            yield()
            delay(1L)
        }
    }

    /** Waits for work on other threads without a fixed sleep. */
    private suspend fun awaitUntil(
        what: String,
        condition: () -> Boolean,
    ) = withTimeout(WAIT_MS) {
        while (!condition()) delay(1L)
        assertTrue(what, condition())
    }

    private companion object {
        const val WAIT_MS = 15_000L
        const val SETTLE_TURNS = 25
    }
}
