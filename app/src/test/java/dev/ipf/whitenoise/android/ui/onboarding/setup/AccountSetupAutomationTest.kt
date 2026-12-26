package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingDeviceDiscoveryFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.state.foundOtherInstallation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The host waits for genuine decisions, auto-acknowledges completed routine Stage 5 checks, and opens Chats once. */
class AccountSetupAutomationTest {
    /** Without a completed discovery notice, single-device stays manual and completion activates once. */
    @Test fun incompleteDeviceConsentRemainsManualAndProceedsToChats() =
        runTest {
            val client =
                FakeSetupClient(
                    setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)),
                )
            var activations = 0
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    {
                        activations++
                        true
                    },
                    {},
                )
            controller.reconnect()
            runCurrent()
            assertEquals(0, activations)
            assertEquals(0, client.requests.size)
            client.executeResult = { setupSnapshot(revision = 4uL, ready = true).also { client.current = it } }
            controller.submit(SetupRequest(3uL, OnboardingStepFfi.SINGLE_DEVICE, OnboardingActionFfi.CONTINUE_ANYWAY))
            runCurrent()
            assertEquals(1, activations)
            assertEquals(1, client.requests.size)
            controller.openChats()
            runCurrent()
            assertEquals(1, activations)
            controller.close()
        }

    /** Other device found + discoveryComplete persists the link offer BEFORE acknowledging once and opens Chats. */
    @Test fun otherInstallationCompleteAutoAcksAfterPersistingOffer() =
        runTest {
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = true,
                        )
                }
            val events = mutableListOf<String>()
            val client =
                FakeSetupClient(snapshot).apply {
                    executeResult = {
                        events += "ack:${it.action.name}"
                        setupSnapshot(revision = 4uL, ready = true).also { next -> current = next }
                    }
                }
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    {
                        events += "activate"
                        true
                    },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { notice ->
                        events += "persist:${foundOtherInstallation(notice)}"
                        true
                    },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(listOf("persist:true", "ack:CONTINUE_ANYWAY", "activate"), events)
            assertEquals(1, client.requests.size)
            controller.close()
        }

    /** No other installation + discoveryComplete auto-acknowledges once with no link offer persisted. */
    @Test fun noneFoundCompleteAutoAcksWithoutLinkOffer() =
        runTest {
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(OnboardingDeviceDiscoveryFfi.NONE_FOUND, discoveryComplete = true)
                }
            val events = mutableListOf<String>()
            val client =
                FakeSetupClient(snapshot).apply {
                    executeResult = {
                        events += "ack:${it.action.name}"
                        setupSnapshot(revision = 4uL, ready = true).also { next -> current = next }
                    }
                }
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    {
                        events += "activate"
                        true
                    },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { notice ->
                        events += "persist:${foundOtherInstallation(notice)}"
                        true
                    },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(listOf("persist:false", "ack:CONTINUE_ANYWAY", "activate"), events)
            assertEquals(1, client.requests.size)
            controller.close()
        }

    /** Failed or incomplete discovery never auto-acknowledges and keeps manual retry controls. */
    @Test fun failedOrIncompleteDiscoveryDoesNotAutoAck() =
        runTest {
            val incomplete =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = false,
                        )
                }
            val failed =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.RETRY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(OnboardingDeviceDiscoveryFfi.UNKNOWN, discoveryComplete = false)
                    it.steps.first { step -> step.step == OnboardingStepFfi.SINGLE_DEVICE }.apply {
                        status = OnboardingStatusFfi.RETRYABLE_FAILURE
                        findings = listOf(setupFinding(OnboardingIssueFfi.TIMED_OUT, null))
                    }
                }
            for (snapshot in listOf(incomplete, failed)) {
                val client = FakeSetupClient(snapshot)
                var persisted = 0
                val controller =
                    AccountSetupController(
                        SETUP_TEST_ACCOUNT,
                        client,
                        backgroundScope,
                        { true },
                        { true },
                        {},
                        onBeforeAutoAcknowledgeSingleDevice = {
                            persisted++
                            true
                        },
                    )
                controller.reconnect()
                runCurrent()
                assertEquals(0, persisted)
                assertTrue(client.requests.isEmpty())
                assertEquals(SetupSurface.Decision, controller.state.value.setupSurface())
                controller.close()
            }
        }

    /** A failed auto-ack clears its latch and error state recovers on reconnect at the same revision. */
    @Test fun failedAutoAckRecoversOnReconnectAtSameRevision() =
        runTest {
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = true,
                        )
                }
            var attempts = 0
            var activations = 0
            val client =
                FakeSetupClient(snapshot).apply {
                    executeResult = {
                        attempts++
                        if (attempts == 1) {
                            error("temporary failure")
                        } else {
                            setupSnapshot(revision = 4uL, ready = true).also { next -> current = next }
                        }
                    }
                }
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    {
                        activations++
                        true
                    },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { true },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(0, activations)
            assertTrue(controller.state.value.error)
            assertTrue(controller.state.value.setupSurface() != SetupSurface.Progress)
            controller.reconnect()
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(1, activations)
            controller.close()
        }

    /** If persisting the link offer fails, auto-acknowledgement aborts and surfaces an error. */
    @Test fun abortedOfferPersistBlocksAutoAck() =
        runTest {
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(
                            OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE,
                            discoveryComplete = true,
                        )
                }
            val client = FakeSetupClient(snapshot)
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    { true },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = { false },
                )
            controller.reconnect()
            runCurrent()
            assertTrue(client.requests.isEmpty())
            assertTrue(controller.state.value.error)
            controller.close()
        }

    /** Discovery reported as UNKNOWN never auto-acknowledges even when discoveryComplete is true. */
    @Test fun unknownDiscoveryCompleteDoesNotAutoAck() =
        runTest {
            val snapshot =
                setupSnapshot(OnboardingStepFfi.SINGLE_DEVICE, listOf(OnboardingActionFfi.CONTINUE_ANYWAY)).also {
                    it.singleDeviceNotice =
                        setupDeviceNotice(OnboardingDeviceDiscoveryFfi.UNKNOWN, discoveryComplete = true)
                }
            val client = FakeSetupClient(snapshot)
            var persisted = 0
            val controller =
                AccountSetupController(
                    SETUP_TEST_ACCOUNT,
                    client,
                    backgroundScope,
                    { true },
                    { true },
                    {},
                    onBeforeAutoAcknowledgeSingleDevice = {
                        persisted++
                        true
                    },
                )
            controller.reconnect()
            runCurrent()
            assertEquals(0, persisted)
            assertTrue(client.requests.isEmpty())
            assertEquals(SetupSurface.Decision, controller.state.value.setupSurface())
            controller.close()
        }

    /** Neither an interrupted checkpoint nor a cancelled flow can trigger automatic activation. */
    @Test fun errorsAndCancellationNeverAutoActivate() {
        val automation = AccountSetupAutomation()
        var activated = 0
        val ready = setupSnapshot(ready = true)
        automation.advance(AccountSetupState(ready, error = true)) { activated++ }
        automation.advance(AccountSetupState(ready.copy(cancellationPending = true))) { activated++ }
        assertEquals(0, activated)
        automation.advance(AccountSetupState(ready)) { activated++ }
        automation.advance(AccountSetupState(ready)) { activated++ }
        assertEquals(1, activated)
    }

    /** Diagnostics remain a presentation choice without submitting any native action. */
    @Test fun detailsToggleDoesNotMutateTheAccount() =
        runTest {
            val client = FakeSetupClient()
            val controller = AccountSetupController(SETUP_TEST_ACCOUNT, client, backgroundScope, { true }, { true }, {})
            controller.toggleDetails()
            assertEquals(true, controller.state.value.detailsExpanded)
            controller.toggleDetails()
            assertFalse(controller.state.value.detailsExpanded)
            assertEquals(0, client.requests.size)
            controller.close()
        }
}
