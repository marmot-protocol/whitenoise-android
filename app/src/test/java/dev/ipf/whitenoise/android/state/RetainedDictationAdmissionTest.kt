package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pauses sends at the same boundaries where account changes and editor writes can interleave. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class RetainedDictationAdmissionTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** An unsaved edit can supersede the UI while the earlier source is still selected by MDK. */
    @Test
    fun failedNewerSaveStillJournalsTheSelectedSource() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            val fixture = mountedFixture(gateway = gateway)
            val state = fixture.appState
            var recorded = false
            fixture.calls.onTokenSendAttempt = {
                val token = fixture.calls.sendTokens.single()
                val journal = state.attachmentCollections.operations.value["tagged-caption-$token"]
                recorded = journal?.sentCaption?.draftUpdatedAtMs == gateway.current?.updatedAtMs
            }
            val shown = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val earlier = launch { state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) { release.await() } }
            val request = retained(state).copy(onPendingShown = { shown.complete(Unit) })
            val send = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
            withTimeout(WAIT_MS) { shown.await() }
            gateway.failSave = true
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("spoken", gateway.current?.content)
            release.complete(Unit)
            earlier.join()
            assertTrue(send.await())
            assertTrue("MDK admission requires a journal for the original save", recorded)
            assertEquals("newer", state.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** A retry can outlive its editor and its in-memory callback. Its existing receipt must still settle. */
    @Test
    fun retrySettlesTheOriginalTokenAcrossASwitch() =
        runWithMainLoop {
            var first = true
            val fixture =
                mountedFixture(sendResult = {
                    if (first) throw MarmotKitException.Publish("refused")
                    successfulSendSummary()
                })
            val state = fixture.appState
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(retained(state)))
            first = false
            val chat = fixture.conversationController
            val failed = chat.optimisticMessages.values.single()
            val token = fixture.calls.sendTokens.single()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            fixture.calls.onTokenSendAttempt = {
                started.complete(Unit)
                check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val retry = launch { chat.retryFailedSend(failed) }
            try {
                withTimeout(WAIT_MS) { started.await() }
                state.switchMediaSessionForTest("other")
            } finally {
                release.countDown()
            }
            retry.join()
            state.switchMediaSessionForTest(ACCOUNT_REF)
            assertEquals(listOf(token, token), fixture.calls.sendTokens)
            val entry = state.attachmentCollections.operations.value["tagged-caption-$token"]
            assertTrue("Retry must settle the source save", entry == null || entry.pendingSentCaption != null)
        }

    /** While the commit lock is held only teardown of this account may prevent local admission. */
    @Test
    fun teardownWhileWaitingForTheCommitLockStopsOnlyItsOwnSend() =
        runWithMainLoop {
            for (ending in listOf(ACCOUNT_REF, "other")) {
                val fixture = mountedFixture()
                val state = fixture.appState
                val release = CompletableDeferred<Unit>()
                val held = launch { state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { release.await() } }
                val send = async { state.sendDictationTranscriptIfOriginUnchanged(retained(state)) }
                withTimeout(WAIT_MS) {
                    val operations = state.attachmentCollections.operations
                    while (operations.value.isEmpty()) delay(1L)
                }
                state.accountSession.teardownSuppression.suppressing(ending) {
                    release.complete(Unit)
                    held.join()
                    assertEquals(ending != ACCOUNT_REF, send.await())
                }
                assertEquals(if (ending == ACCOUNT_REF) 0 else 1, fixture.calls.tokenSend.get())
            }
        }

    /** Reserves a mounted transcript with no staged files. */
    private fun retained(state: WhiteNoiseAppState) =
        dictationRequest(state).copy(
            reserveMountedText = {
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("spoken"))
                true
            },
        )

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
