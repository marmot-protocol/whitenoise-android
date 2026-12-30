package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingCheckPurposeFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** Network and foreground recovery use only the current failed check's native grant. */
class AccountSetupAutomaticRetryCoverageTest {
    /** Overlapping recovery events make one attempt while a retry is already in flight. */
    @Test fun overlappingRecoveryEventsRetryFailedCheckOnce() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val controller = connectivityController(client, restored)
            controller.reconnect()
            runCurrent()
            val release = CompletableDeferred<Unit>()
            client.hold = release
            restored.tryEmit(1L)
            runCurrent()
            restored.tryEmit(2L)
            controller.foregroundRetry.onBackgrounded()
            controller.foregroundRetry.onForegrounded()
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertEquals(
                listOf(SetupRequest(3uL, OnboardingStepFfi.INBOX_RELAYS, OnboardingActionFfi.RETRY)),
                client.requests,
            )
            assertFalse(controller.state.value.staleDecision)
            controller.close()
        }

    /** A retry can start after the last enabled frame but before Save reaches the controller. */
    @Test fun directorySaveWhileRetryingStaysAvailable() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot()).apply { savedSelectedRelaysOnly = true }
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            val controller = connectivityController(client, restored)
            controller.reconnect()
            runCurrent()
            val release = CompletableDeferred<Unit>()
            client.hold = release
            restored.tryEmit(1L)
            runCurrent()
            assertTrue(controller.state.value.busy)
            assertFalse(controller.reconnect(change = false))
            release.complete(Unit)
            runCurrent()
            assertTrue(controller.reconnect(change = false))
            runCurrent()
            assertEquals(false, controller.state.value.selectedRelaysOnly)
            controller.close()
        }

    /** A change waiting to publish, or a proposal under review, waits for the user. */
    @Test fun regainedConnectionLeavesPendingDecisionsToTheUser() =
        runTest {
            listOf(refusedPublicationSnapshot(), relayPreviewSnapshot()).forEach { snapshot ->
                val client = FakeSetupClient(snapshot)
                val restored = MutableSharedFlow<Long>(extraBufferCapacity = 8)
                val controller = connectivityController(client, restored)
                controller.reconnect()
                runCurrent()
                restored.tryEmit(1L)
                runCurrent()
                assertTrue(client.requests.isEmpty())
                controller.close()
            }
        }

    /** A Save refused for a changed or invalid record keeps its explanation until the user taps Retry. */
    @Test fun refusedChangedRecordWaitsForTheUsersRetry() =
        runTest {
            mapOf(
                OnboardingCheckPurposeFfi.SOURCE_FRESHNESS to R.string.setup_problem_save_record_changed,
                OnboardingCheckPurposeFfi.DECLARATION_VALIDATION to R.string.setup_problem_save_not_published,
            ).forEach { (purpose, problem) ->
                val client = FakeSetupClient(refusedSaveSnapshot(OnboardingIssueFfi.RECORD_CHANGED, purpose))
                val restored = MutableSharedFlow<Long>(extraBufferCapacity = 1)
                val controller = connectivityController(client, restored)
                controller.reconnect()
                runCurrent()
                restored.tryEmit(1L)
                controller.foregroundRetry.onBackgrounded()
                controller.foregroundRetry.onForegrounded()
                runCurrent()
                assertTrue(client.requests.isEmpty())
                assertEquals(
                    problem,
                    controller.state.value
                        .stepGuidance()
                        ?.problem,
                )
                val retry = SetupRequest(3uL, OnboardingStepFfi.INBOX_RELAYS, OnboardingActionFfi.RETRY)
                assertEquals(listOf(OnboardingActionFfi.RETRY to true), controller.state.value.decisionButtons())
                controller.submit(retry)
                runCurrent()
                assertEquals(listOf(retry), client.requests)
                controller.close()
            }
        }

    /** A Save refused because a relay did not answer the freshness check is transient and still retries. */
    @Test fun refusedSaveForAnUnreachableRelayRetriesOnRecovery() =
        runTest {
            val client = FakeSetupClient(refusedSaveSnapshot())
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            val controller = connectivityController(client, restored)
            controller.reconnect()
            runCurrent()
            restored.tryEmit(1L)
            runCurrent()
            assertEquals(OnboardingActionFfi.RETRY, client.requests.single().action)
            controller.close()
        }

    /** A proposal installed before the authoritative reread is shown without retrying it. */
    @Test fun newlyPendingRepairPreventsAutomaticRetry() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            client.current = refusedPublicationSnapshot().copy(revision = 4uL)
            controller.retryFailedCheck()
            runCurrent()
            assertTrue(client.requests.isEmpty())
            assertEquals(
                client.current.proposal,
                controller.state.value.snapshot
                    ?.proposal,
            )
            controller.close()
        }

    /** A native retry that throws before advancing leaves manual Retry and later wakes available. */
    @Test fun transientAutomaticRetryFailureKeepsTheDecision() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            client.fail = true
            controller.retryFailedCheck()
            runCurrent()
            assertFalse(controller.state.value.error)
            assertEquals(
                OnboardingActionFfi.RETRY,
                controller.state.value
                    .decisionButtons()
                    .first()
                    .first,
            )
            client.fail = false
            controller.retryFailedCheck()
            runCurrent()
            assertEquals(2, client.requests.size)
            controller.close()
        }

    /** A held Save owns the controller until it finishes. Neither wake races the signed operation. */
    @Test fun recoveryLeavesAnAlreadyRunningApprovalAlone() =
        runTest {
            val client = FakeSetupClient(relayPreviewSnapshot())
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            val controller = connectivityController(client, restored)
            controller.reconnect()
            runCurrent()
            val release = CompletableDeferred<Unit>()
            client.hold = release
            val approve = SetupRequest(4uL, OnboardingStepFfi.RELAYS, OnboardingActionFfi.APPROVE_REPAIR)
            controller.submit(approve)
            runCurrent()
            restored.tryEmit(1L)
            controller.foregroundRetry.onBackgrounded()
            controller.foregroundRetry.onForegrounded()
            runCurrent()
            assertEquals(listOf(approve), client.requests)
            release.complete(Unit)
            runCurrent()
            controller.close()
        }

    /** If Retry advanced before throwing, Resume can restart the interrupted native check. */
    @Test fun interruptedRetryAfterNativeResetOffersResume() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            client.executeResult = {
                client.current =
                    failedStep(
                        OnboardingStepFfi.INBOX_RELAYS,
                        emptyList(),
                        emptyList(),
                        status = OnboardingStatusFfi.PENDING,
                    ).copy(revision = 4uL)
                error("The retry failed after saving its reset")
            }
            controller.retryFailedCheck()
            runCurrent()
            assertTrue(controller.state.value.showsSetupFailure)
            assertEquals(
                4uL,
                controller.state.value.snapshot
                    ?.revision,
            )
            controller.close()
        }

    /** Connectivity recovery cannot start a native check while Android withholds the setup route. */
    @Test fun networkRecoveryWaitsForAnEligibleWake() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            var allowed = false
            val controller = connectivityController(client, restored, automaticRetryAllowed = { allowed })
            controller.reconnect()
            runCurrent()
            restored.tryEmit(1L)
            runCurrent()
            assertTrue(client.requests.isEmpty())
            allowed = true
            client.beforeSnapshot = { allowed = false }
            restored.tryEmit(2L)
            runCurrent()
            assertTrue(client.requests.isEmpty())
            allowed = true
            client.beforeSnapshot = {}
            restored.tryEmit(3L)
            runCurrent()
            assertEquals(OnboardingActionFfi.RETRY, client.requests.single().action)
            controller.close()
        }

    /** A retained setup retries one observed background return, independent of the Activity that delivers it. */
    @Test fun retainedSetupRetriesOnceOnWarmForeground() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot())
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            controller.foregroundRetry.onForegrounded()
            runCurrent()
            assertTrue(client.requests.isEmpty())
            controller.foregroundRetry.onBackgrounded()
            controller.foregroundRetry.onForegrounded()
            runCurrent()
            controller.foregroundRetry.onForegrounded()
            runCurrent()
            assertEquals(1, client.requests.size)
            assertEquals(OnboardingActionFfi.RETRY, client.requests.single().action)
            controller.close()
        }

    /**
     * A restricted setup shows MDK's saved choice when it mounts, keeps it through an automatic retry, and reads it
     * from MDK again when Resume or a restart mounts the setup, so Android never holds a copy of its own.
     */
    @Test fun restrictedSetupReadsMdksChoiceOnEveryMount() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot()).apply { savedSelectedRelaysOnly = true }
            val restored = MutableSharedFlow<Long>(extraBufferCapacity = 8)
            val controller = connectivityController(client, restored)
            controller.reconnect()
            runCurrent()
            assertEquals(true, controller.state.value.selectedRelaysOnly)
            restored.tryEmit(1L)
            runCurrent()
            assertEquals(OnboardingActionFfi.RETRY, client.requests.single().action)
            assertEquals(true, controller.state.value.selectedRelaysOnly)
            controller.reconnect()
            runCurrent()
            assertEquals(2, client.selectedRelaysOnlyReads)
            controller.close()
            val restarted = connectivityController(client, MutableSharedFlow())
            restarted.reconnect()
            runCurrent()
            assertEquals(true, restarted.state.value.selectedRelaysOnly)
            assertEquals(3, client.selectedRelaysOnlyReads)
            restarted.close()
        }

    /** Widening must come from a live setup and be confirmed by MDK, even when the network is down. */
    @Test fun directoryChangeSurvivesRemountAndRejectsLateActions() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot()).apply { savedSelectedRelaysOnly = true }
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            client.failDirectoryChange = true
            controller.reconnect(change = false)
            runCurrent()
            assertEquals(true, controller.state.value.selectedRelaysOnly)
            assertTrue(controller.state.value.error)
            client.failDirectoryChange = false
            controller.reconnect(change = false)
            runCurrent()
            assertEquals(false, controller.state.value.selectedRelaysOnly)
            controller.close()
            controller.reconnect(change = true)
            runCurrent()
            val restarted = connectivityController(client, MutableSharedFlow())
            restarted.reconnect()
            runCurrent()
            assertEquals(false, restarted.state.value.selectedRelaysOnly)
            restarted.close()
        }

    /** An unreadable choice shows as unknown, never as the ordinary setup, and the setup itself still loads. */
    @Test fun unreadableChoiceStaysUnknown() =
        runTest {
            val client = FakeSetupClient(inboxDiscoveryIncompleteSnapshot()).apply { savedSelectedRelaysOnly = null }
            val controller = connectivityController(client, MutableSharedFlow())
            controller.reconnect()
            runCurrent()
            assertEquals(null, controller.state.value.selectedRelaysOnly)
            assertEquals(1, client.selectedRelaysOnlyReads)
            assertEquals(client.current, controller.state.value.snapshot)
            assertFalse(controller.state.value.error)
            controller.close()
        }

    /** The production client reads the choice MDK saved for its own account, away from the calling thread. */
    @Test fun productionClientReadsMdksSavedChoice() =
        runTest {
            val caller = Thread.currentThread()
            var readThread: Thread? = null
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, arguments ->
                    check(method.name == "accountSelectedRelaysOnly") { "Unexpected native call: ${method.name}" }
                    readThread = Thread.currentThread()
                    arguments?.single() == SETUP_TEST_ACCOUNT
                } as MarmotInterface
            assertTrue(MarmotAccountSetupClient(native, SETUP_TEST_ACCOUNT).selectedRelaysOnly())
            assertFalse(MarmotAccountSetupClient(native, "another-account").selectedRelaysOnly())
            assertTrue(readThread != null && readThread !== caller)
        }

    /** Builds a controller over [client] whose connectivity recovery arrives through [restored]. */
    private fun TestScope.connectivityController(
        client: FakeSetupClient,
        restored: MutableSharedFlow<Long>,
        automaticRetryAllowed: () -> Boolean = { true },
    ) = AccountSetupController(
        SETUP_TEST_ACCOUNT,
        client,
        backgroundScope,
        { true },
        { true },
        {},
        connectivityRestored = restored,
        automaticRetryAllowed = automaticRetryAllowed,
    )
}
