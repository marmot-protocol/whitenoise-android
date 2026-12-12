package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Invite acceptance contention retries and composer draft ownership across durable acceptance (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryInviteDraftIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun acceptInviteRetriesAClosedRuntimeWorkerWithoutRollingBackOrReportingAnError() =
        runTest { assertInviteRetriesTransientFailure(MarmotKitException.TransportClosed()) }

    @Test
    fun acceptInviteRetriesAConnectGapWithoutRollingBackOrReportingAnError() =
        runTest {
            assertInviteRetriesTransientFailure(connectRelayFailure())
        }

    @Test
    fun acceptInviteRetriesTypedContentionWithoutRollingBackOrReportingAnError() =
        runTest {
            listOf(
                MarmotKitException.AccountWorkerBusy(),
                MarmotKitException.RuntimeBusy(),
                MarmotKitException.AccountSessionBusy(),
                MarmotKitException.StorageBusy("database is locked"),
            ).forEach { assertInviteRetriesTransientFailure(it) }
        }

    @Test
    fun acceptInviteRollsBackOnceAfterPersistentContentionExhaustsTheRetryBudget() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    throw MarmotKitException.StorageBusy("database is locked")
                }
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(IDEMPOTENT_CONTENTION_RETRY_ATTEMPTS, attempts)
            assertTrue(controller.group.pendingConfirmation)
            assertTrue(appState.toast?.diagnosticReport?.contains("operation=GROUP_INVITE_ACCEPT") == true)
            assertTrue(appState.toast?.diagnosticReport?.contains("error=RESOURCE_BUSY") == true)
        }

    @Test
    fun cancellingInviteAcceptanceDuringContentionBackoffRollsBackSilently() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    throw MarmotKitException.AccountWorkerBusy()
                }
            val acceptance = async { controller.acceptInvite(notify = false) }
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(5, attempts)
            assertFalse(controller.group.pendingConfirmation)
            acceptance.cancelAndJoin()
            assertTrue(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    @Test
    fun acceptsInviteAfterTenSecondsOfWorkerContention() =
        runTest {
            val appState = appState()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                pendingInviteController(appState) { _, _ ->
                    attempts += 1
                    assertFalse(controller.group.pendingConfirmation)
                    assertEquals(null, appState.toast)
                    if (testScheduler.currentTime < 10_000L) throw MarmotKitException.AccountWorkerBusy()
                    group(pendingConfirmation = false)
                }
            val acceptance = async { controller.acceptInvite(notify = false) }
            advanceTimeBy(10_000L)
            assertFalse(acceptance.isCompleted)
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(5, attempts)
            assertTrue(acceptance.await())
            assertEquals(6, attempts)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    @Test
    fun repeatedInviteTapIsDroppedWhileContentionRetryIsInFlight() =
        runTest {
            val appState = appState()
            val firstAttemptGate = SendGate()
            var attempts = 0
            val controller =
                pendingInviteController(appState) { _, _ ->
                    if (++attempts == 1) {
                        firstAttemptGate.pause()
                        throw MarmotKitException.AccountWorkerBusy()
                    }
                    group(pendingConfirmation = false)
                }
            val firstAcceptance = async { controller.acceptInvite(notify = false) }
            firstAttemptGate.entered.await()
            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(1, attempts)
            assertEquals(null, appState.toast)
            firstAttemptGate.open()
            assertTrue(firstAcceptance.await())
            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
        }

    @Test
    fun durableAcceptanceClearsTheCapturedComposerDraft() {
        val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("hello")) }
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))
        appState.clearDraftAfterSuccessfulSend(pendingClear)
        assertEquals(null, appState.draftFor(GROUP_ID))
    }

    @Test
    fun durableAcceptanceDoesNotClearANewerComposerDraft() {
        val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("first message")) }
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))
        appState.setDraft(GROUP_ID, TextFieldValue("next message"))
        appState.clearDraftAfterSuccessfulSend(pendingClear)
        assertEquals("next message", appState.draftFor(GROUP_ID))
    }

    @Test
    fun terminalFailureRestoresTheCapturedComposerExpansion() =
        runTest {
            val appState = appState().apply { setDraftWithManualExpansion("restore height", 240f) }
            val controller =
                textController(appState) { _, _, _, _ ->
                    assertNull(appState.expansionPref())
                    throw relayRejectedFailure()
                }
            appState.sendConversationText(controller, "restore height")
            assertEquals(manualExpansion(240f), appState.expansionPref())
        }

    @Test
    fun lateDurableAcceptanceCannotDeleteANewerDraftsComposerExpansion() =
        runTest {
            val appState = appState().apply { setDraftWithManualExpansion("first", 240f) }
            val publishGate = SendGate()
            val controller =
                textController(appState) { _, _, _, _ ->
                    publishGate.pause()
                    successfulSendSummary()
                }
            val send = async { appState.sendConversationText(controller, "first") }
            publishGate.entered.await()
            assertNull(appState.expansionPref())
            appState.setDraftWithManualExpansion("next", 300f)
            publishGate.open()
            send.await()
            assertEquals(manualExpansion(300f), appState.expansionPref())
        }

    @Test
    fun preAcceptanceFailureKeepsTheComposerDraftForRehydration() =
        runTest {
            val appState = appState().apply { setDraft(GROUP_ID, TextFieldValue("survives restart")) }
            val controller = textController(appState) { _, _, _, _ -> throw relayRejectedFailure() }
            appState.sendConversationText(controller, "survives restart")
            assertEquals("survives restart", appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
        }

    private fun pendingInviteController(
        appState: WhiteNoiseAppState,
        acceptor: InviteAcceptor,
    ) = ConversationController(appState, group(pendingConfirmation = true), memberSnapshot(), inviteAcceptor = acceptor)

    private suspend fun assertInviteRetriesTransientFailure(failure: Throwable) {
        val appState = appState()
        var attempts = 0
        lateinit var controller: ConversationController
        controller =
            pendingInviteController(appState) { account, groupIdHex ->
                attempts += 1
                assertEquals(ACCOUNT_REF, account)
                assertEquals(GROUP_ID, groupIdHex)
                assertFalse(controller.group.pendingConfirmation)
                if (attempts == 1) throw failure
                group(pendingConfirmation = false)
            }
        assertTrue(controller.acceptInvite(notify = false))
        assertEquals(2, attempts)
        assertFalse(controller.group.pendingConfirmation)
        assertEquals(null, appState.toast)
    }

    private fun WhiteNoiseAppState.expansionPref(): RetainedComposerExpansion? {
        val retention = composerExpansionStateRetention
        return retention.preferenceFor(ACCOUNT_REF, GROUP_ID)
    }

    private fun WhiteNoiseAppState.setDraftWithManualExpansion(
        text: String,
        heightDp: Float,
    ) {
        setDraft(GROUP_ID, TextFieldValue(text))
        composerExpansionStateRetention.update(
            ACCOUNT_REF,
            GROUP_ID,
            manualExpansion(heightDp),
            composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        )
    }
}
