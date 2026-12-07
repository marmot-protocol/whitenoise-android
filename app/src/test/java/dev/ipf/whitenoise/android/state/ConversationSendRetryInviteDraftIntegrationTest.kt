package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.CompletableDeferred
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
internal class ConversationSendRetryInviteDraftIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun acceptInviteRetriesAClosedRuntimeWorkerWithoutRollingBackOrReportingAnError() =
        runTest {
            val appState = appState()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { account, groupIdHex ->
                        attempts += 1
                        assertEquals(ACCOUNT_REF, account)
                        assertEquals(GROUP_ID, groupIdHex)
                        assertFalse(controller.group.pendingConfirmation)
                        if (attempts == 1) throw MarmotKitException.TransportClosed()
                        group(pendingConfirmation = false)
                    },
                )

            assertTrue(controller.acceptInvite(notify = false))

            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    @Test
    fun acceptInviteRetriesAConnectGapWithoutRollingBackOrReportingAnError() =
        runTest {
            val appState = appState()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { _, _ ->
                        attempts += 1
                        assertFalse(controller.group.pendingConfirmation)
                        if (attempts == 1) {
                            throw MarmotKitException.Publish("connect relay failed")
                        }
                        group(pendingConfirmation = false)
                    },
                )

            assertTrue(controller.acceptInvite(notify = false))

            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    /** Keeps one logical acceptance pending across typed transient runtime contention. */
    @Test
    fun acceptInviteRetriesTypedContentionWithoutRollingBackOrReportingAnError() =
        runTest {
            val transientFailures =
                listOf(
                    MarmotKitException.AccountWorkerBusy(),
                    MarmotKitException.RuntimeBusy(),
                    MarmotKitException.AccountSessionBusy(),
                    MarmotKitException.StorageBusy("database is locked"),
                )

            transientFailures.forEach { transientFailure ->
                val appState = appState()
                var attempts = 0
                lateinit var controller: ConversationController
                controller =
                    ConversationController(
                        appState = appState,
                        initialGroup = group(pendingConfirmation = true),
                        initialMemberSnapshot = memberSnapshot(),
                        inviteAcceptor = { _, _ ->
                            attempts += 1
                            assertFalse(controller.group.pendingConfirmation)
                            if (attempts == 1) throw transientFailure
                            group(pendingConfirmation = false)
                        },
                    )

                assertTrue(controller.acceptInvite(notify = false))

                assertEquals(2, attempts)
                assertFalse(controller.group.pendingConfirmation)
                assertEquals(null, appState.toast)
            }
        }

    /** Exhaustion restores the authoritative invite once and reports one actionable failure. */
    @Test
    fun acceptInviteRollsBackOnceAfterPersistentContentionExhaustsTheRetryBudget() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { _, _ ->
                        attempts += 1
                        throw MarmotKitException.StorageBusy("database is locked")
                    },
                )

            assertFalse(controller.acceptInvite(notify = false))

            assertEquals(IDEMPOTENT_CONTENTION_RETRY_ATTEMPTS, attempts)
            assertTrue(controller.group.pendingConfirmation)
            assertTrue(appState.toast?.diagnosticReport?.contains("operation=GROUP_INVITE_ACCEPT") == true)
            assertTrue(appState.toast?.diagnosticReport?.contains("error=RESOURCE_BUSY") == true)
        }

    /** Cancellation restores truthful invite state without presenting an error. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancellingInviteAcceptanceDuringContentionBackoffRollsBackSilently() =
        runTest {
            val appState = appState()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { _, _ ->
                        attempts += 1
                        throw MarmotKitException.AccountWorkerBusy()
                    },
                )
            val acceptance = async { controller.acceptInvite(notify = false) }

            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(5, attempts)
            assertFalse(controller.group.pendingConfirmation)

            acceptance.cancelAndJoin()

            assertTrue(controller.group.pendingConfirmation)
            assertEquals(null, appState.toast)
        }

    /** A catch-up longer than the original retry budget retains one optimistic acceptance. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun acceptsInviteAfterTenSecondsOfWorkerContention() =
        runTest {
            val appState = appState()
            var attempts = 0
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { _, _ ->
                        attempts += 1
                        assertFalse(controller.group.pendingConfirmation)
                        assertEquals(null, appState.toast)
                        if (testScheduler.currentTime < 10_000L) throw MarmotKitException.AccountWorkerBusy()
                        group(pendingConfirmation = false)
                    },
                )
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

    /** A repeated tap cannot start another logical accept while the first one is pending. */
    @Test
    fun repeatedInviteTapIsDroppedWhileContentionRetryIsInFlight() =
        runTest {
            val appState = appState()
            val firstAttemptStarted = CompletableDeferred<Unit>()
            val releaseFirstAttempt = CompletableDeferred<Unit>()
            var attempts = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(pendingConfirmation = true),
                    initialMemberSnapshot = memberSnapshot(),
                    inviteAcceptor = { _, _ ->
                        attempts += 1
                        if (attempts == 1) {
                            firstAttemptStarted.complete(Unit)
                            releaseFirstAttempt.await()
                            throw MarmotKitException.AccountWorkerBusy()
                        }
                        group(pendingConfirmation = false)
                    },
                )
            val firstAcceptance = async { controller.acceptInvite(notify = false) }
            firstAttemptStarted.await()

            assertFalse(controller.acceptInvite(notify = false))
            assertEquals(1, attempts)
            assertEquals(null, appState.toast)

            releaseFirstAttempt.complete(Unit)
            assertTrue(firstAcceptance.await())
            assertEquals(2, attempts)
            assertFalse(controller.group.pendingConfirmation)
        }

    @Test
    fun durableAcceptanceClearsTheCapturedComposerDraft() {
        val appState = appState()
        appState.setDraft(GROUP_ID, TextFieldValue("hello"))
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))

        appState.clearDraftAfterSuccessfulSend(pendingClear)

        assertEquals(null, appState.draftFor(GROUP_ID))
    }

    @Test
    fun durableAcceptanceDoesNotClearANewerComposerDraft() {
        val appState = appState()
        appState.setDraft(GROUP_ID, TextFieldValue("first message"))
        val pendingClear = requireNotNull(appState.captureDraftForSend(ACCOUNT_REF, GROUP_ID))
        appState.setDraft(GROUP_ID, TextFieldValue("next message"))

        appState.clearDraftAfterSuccessfulSend(pendingClear)

        assertEquals("next message", appState.draftFor(GROUP_ID))
    }

    /** A definite post-acceptance failure restores the geometry captured with its draft. */
    @Test
    fun terminalFailureRestoresTheCapturedComposerExpansion() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("restore height"))
            appState.composerExpansionStateRetention.update(
                ACCOUNT_REF,
                GROUP_ID,
                manualExpansion(240f),
                appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
            )
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                        throw MarmotKitException.Publish("relay rejected event")
                    },
                )

            appState.sendConversationText(controller, "restore height")

            assertEquals(
                manualExpansion(240f),
                appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
        }

    /** A stale durable callback cannot remove geometry selected for a newer draft generation. */
    @Test
    fun lateDurableAcceptanceCannotDeleteANewerDraftsComposerExpansion() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("first"))
            appState.composerExpansionStateRetention.update(
                ACCOUNT_REF,
                GROUP_ID,
                manualExpansion(240f),
                appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
            )
            val publishStarted = CompletableDeferred<Unit>()
            val finishPublish = CompletableDeferred<Unit>()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        publishStarted.complete(Unit)
                        finishPublish.await()
                        SendSummaryFfi(
                            published = 1u,
                            messageIds = listOf(CONFIRMED_MESSAGE_ID),
                            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                        )
                    },
                )
            val send = async { appState.sendConversationText(controller, "first") }
            publishStarted.await()
            assertNull(appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))

            appState.setDraft(GROUP_ID, TextFieldValue("next"))
            appState.composerExpansionStateRetention.update(
                ACCOUNT_REF,
                GROUP_ID,
                manualExpansion(300f),
                appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
            )
            finishPublish.complete(Unit)
            send.await()

            assertEquals(
                manualExpansion(300f),
                appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
            )
        }

    @Test
    fun preAcceptanceFailureKeepsTheComposerDraftForRehydration() =
        runTest {
            val appState = appState()
            appState.setDraft(GROUP_ID, TextFieldValue("survives restart"))
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    textPublisher = { _, _, _, _ ->
                        throw MarmotKitException.Publish("relay rejected event")
                    },
                )

            appState.sendConversationText(controller, "survives restart")

            assertEquals("survives restart", appState.draftFor(GROUP_ID))
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }
}
