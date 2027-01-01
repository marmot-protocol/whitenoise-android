package dev.ipf.whitenoise.android.ui.devices

import android.Manifest
import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementNative
import dev.ipf.whitenoise.android.state.LinkedDeviceSettingsPatch
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * Enforces biometric-or-PIN Keystore CryptoObject authentication across device-linking consent, starting a new
 * link/move, removing a linked device, and repairing a device link (#5102).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class DeviceLinkAuthCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Production crypto gate, BiometricPrompt launcher, lifecycle cancel, and route call sites stay wired. */
    @Test
    fun deviceLinkAuthWiringPreservesBiometricOrCredentialCryptoBinding() {
        val gateSource = appModuleSource(AUTH_GATE)
        assertTrue("KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL" in gateSource)
        val promptFn = gateSource.functionBody("authenticateDeviceLinkPrompt")
        assertTrue("setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)" in promptFn)
        assertTrue(".authenticate(cryptoObject, session, host.mainExecutor, callback)" in promptFn)
        val verifyFn = gateSource.functionBody("verifyDeviceLinkConsentResult")
        assertTrue("AUTHENTICATION_RESULT_TYPE_BIOMETRIC" in verifyFn)
        assertTrue("AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL" in verifyFn)
        assertTrue("verifyExpectedAuthCipher(" in verifyFn)
        val rememberFn = gateSource.functionBody("rememberDeviceLinkActionAuth")
        assertTrue("onDispose(gate::cancel)" in rememberFn)
        assertTrue("LifecycleEventEffect(Lifecycle.Event.ON_STOP) { gate.interrupt() }" in rememberFn)
        assertTrue("auth.authorize(" in gateSource.functionBody("authorizeDeviceLinkStart"))

        val routeSource = appModuleSource(LINKED_DEVICES_ROUTE)
        assertTrue("authorizeDeviceLinkStart(" in routeSource)
        assertTrue("auth.authorize(" in routeSource.functionBody("LinkedDevicesDialogs"))
        assertTrue("auth.authorize(" in routeSource.functionBody("LinkedDeviceDetailRoute"))
        assertTrue("onDispose(auth::cancel)" in routeSource.functionBody("LinkedDeviceDetailRoute"))
        assertTrue("if (device.removalPending) auth.cancel()" in routeSource.functionBody("LinkedDeviceDetailRoute"))

        val offerSteps = appModuleSource(DEVICE_LINK_OFFER).functionBody("DeviceLinkOfferSteps")
        assertTrue("rememberLinkedDevicesAuth(" in offerSteps)
        assertTrue("authorizeDeviceLinkStart(" in offerSteps)
        assertTrue("onStartNewLink = startNewLink" in offerSteps)
        assertTrue("failureMessage = unlockFailure?.failureMessage" in offerSteps)
        val consentGate = appModuleSource(CONSENT).functionBody("DeviceLinkConsentGate")
        assertTrue("LifecycleEventEffect(Lifecycle.Event.ON_STOP)" in consentGate)
        assertTrue("device.interrupt()" in consentGate)
    }

    /** No production source outside DeviceLinkAuthGate may invoke DeviceLinkController.start() ungated. */
    @Test
    fun noProductionSourceStartsDeviceLinkWithoutAuthGate() {
        val mainJavaRoot = appModuleFile("src/main/java")
        val ungatedImportCallers = mutableListOf<String>()
        val ungatedControllerCallers = mutableListOf<String>()
        val ungatedNativeCallers = mutableListOf<String>()
        val allowedControllerFiles = setOf("DeviceLinkAuthGate.kt", "DeviceLinkController.kt")
        val allowedNativeFiles = setOf("DeviceLinkController.kt", "DeviceLinkBinding.kt")
        val startImport =
            Regex("""^import\s+dev\.ipf\.whitenoise\.android\.state\.start(?:\s|$)""", RegexOption.MULTILINE)
        mainJavaRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                val rel = file.relativeTo(mainJavaRoot).path
                if (startImport.containsMatchIn(text) && file.name != "DeviceLinkAuthGate.kt") {
                    ungatedImportCallers += rel
                }
                if ("DeviceLinkController" in text && ".start()" in text && file.name !in allowedControllerFiles) {
                    ungatedControllerCallers += rel
                }
                if ("startDeviceLink(" in text && file.name !in allowedNativeFiles) {
                    ungatedNativeCallers += rel
                }
            }
        assertEquals(emptyList<String>(), ungatedImportCallers)
        assertEquals(emptyList<String>(), ungatedControllerCallers)
        assertEquals(emptyList<String>(), ungatedNativeCallers)
    }

    /** DeviceLinkConsentGate unlocks on verified biometric or PIN and re-locks on ON_STOP. */
    @Test
    fun consentGateAcceptsBiometricOrDeviceCredentialAndRelocksOnStop() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val harness = ScriptedAuthHarness(composeRule.activity)
        mountConsentGate(lifecycleOwner, harness)

        // Forged cipher stays locked.
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { harness.deliverForgedSuccess() }
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()

        // Verified biometric unlocks comparison.
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { harness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC) }
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()

        // Backgrounding (ON_STOP) re-locks comparison.
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()

        // Returning and verifying with device credential (PIN) unlocks comparison again.
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread {
            harness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
        }
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()
    }

    /** Incoming link approval fails closed on auth error when locked, and proceeds when no screen lock is set. */
    @Test
    fun consentGateAllowsNoScreenLockAndFailsClosedOnAuthError() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val harness = ScriptedAuthHarness(composeRule.activity).apply { failKeystore = true }
        mountConsentGate(lifecycleOwner, harness)

        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.onNodeWithText(string(R.string.app_lock_auth_unavailable)).assertIsDisplayed()
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()

        harness.failKeystore = false
        harness.available = false
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()

        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()
    }

    /** Starting a new link or move requires auth; returning to an in-progress link does not prompt. */
    @Test
    fun startingNewLinkOrMoveRequiresAuthWhileReturningToInProgressDoesNot() =
        runTest {
            val native = ScriptedDeviceLinkNative()
            val controller =
                DeviceLinkController(ACCOUNT, native).apply {
                    refreshRoster()
                    refreshLink()
                }
            val opened = mutableListOf<LinkedDevicesPage>()
            val failures = mutableListOf<CredentialOutcome>()
            val authHarness = ScriptedAuthHarness(composeRule.activity, onFailed = { failures += it })
            val actions =
                linkedDevicesActions(this, controller, deviceManagement(FakeManagementNative()), authHarness.gate) {
                    opened += it
                }

            actions.onLinkThisDevice()
            assertEquals(listOf(R.string.link_device_auth_title), authHarness.requestedTitles)
            authHarness.deliverCancel()
            advanceUntilIdle()
            assertEquals(0, native.startCalls)
            assertTrue(opened.isEmpty())

            authHarness.failKeystore = true
            actions.onLinkThisDevice()
            advanceUntilIdle()
            assertEquals(listOf(CredentialOutcome.Cancelled, CredentialOutcome.Unavailable), failures)
            assertEquals(0, native.startCalls)

            authHarness.failKeystore = false
            actions.onLinkThisDevice()
            authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
            advanceUntilIdle()
            assertEquals(1, native.startCalls)
            assertEquals(listOf(LinkedDevicesPage(linking = true)), opened)

            native.snapshot =
                DeviceLinkSnapshotFfi(NewDeviceLinkStateFfi.WaitingForAnswer, emptyList(), emptyList(), false)
            controller.refreshLink()
            val promptCountBeforeReopen = authHarness.requestedTitles.size
            actions.onLinkThisDevice()
            advanceUntilIdle()
            assertEquals(promptCountBeforeReopen, authHarness.requestedTitles.size)
            assertEquals(2, opened.size)
        }

    /** Move prompt uses move title when enrolled; unenrolled devices start without demanding a screen lock. */
    @Test
    fun moveUsesMoveTitleAndUnenrolledDeviceProceedsDirectly() =
        runTest {
            val native =
                ScriptedDeviceLinkNative().apply {
                    devices =
                        listOf(
                            ffiLinkedDevice("self", isThisDevice = true),
                            ffiLinkedDevice("tablet", isThisDevice = false),
                        )
                }
            val controller =
                DeviceLinkController(ACCOUNT, native).apply {
                    refreshRoster()
                    refreshLink()
                }
            val authHarness = ScriptedAuthHarness(composeRule.activity)
            val actions =
                linkedDevicesActions(this, controller, deviceManagement(FakeManagementNative()), authHarness.gate) {}

            actions.onLinkThisDevice()
            assertEquals(R.string.device_move_auth_title, authHarness.requestedTitles.last())
            authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
            advanceUntilIdle()
            assertEquals(1, native.startCalls)

            authHarness.available = false
            actions.onLinkThisDevice()
            advanceUntilIdle()
            assertEquals(2, native.startCalls)
        }

    /** Removing a linked device requires verified auth when a screen lock is set and proceeds when unenrolled. */
    @Test
    fun removingLinkedDeviceRequiresVerifiedAuthWhenEnrolledAndProceedsWhenUnenrolled() =
        runTest {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
            val managementNative = FakeManagementNative()
            val management = deviceManagement(managementNative)
            val failures = mutableListOf<CredentialOutcome>()
            val authHarness = ScriptedAuthHarness(composeRule.activity, onFailed = { failures += it })

            composeRule.setContent {
                WhiteNoiseTheme {
                    LinkedDeviceDetailRoute(
                        device = fixtureDevice("tablet", label = "Tablet"),
                        management = management,
                        scope = this@runTest,
                        auth = authHarness.gate,
                        onClose = {},
                    )
                }
            }

            // Enrolled device: confirm removal, then cancel auth -> MDK remove is never called.
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals(listOf(R.string.device_detail_remove_auth_title), authHarness.requestedTitles)
            authHarness.deliverCancel()
            advanceUntilIdle()
            assertTrue(managementNative.removedSlots.isEmpty())

            // Enrolled device: keystore failure fails closed.
            authHarness.failKeystore = true
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            advanceUntilIdle()
            assertEquals(listOf(CredentialOutcome.Cancelled, CredentialOutcome.Unavailable), failures)
            assertTrue(managementNative.removedSlots.isEmpty())

            // Enrolled device: confirm removal and authenticate with biometric -> MDK remove runs.
            authHarness.failKeystore = false
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
            advanceUntilIdle()
            assertEquals(listOf("tablet"), managementNative.removedSlots)

            // Unenrolled device (no screen lock): confirm removal proceeds directly without demanding a screen lock.
            authHarness.available = false
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_TAG).performScrollTo().performClick()
            composeRule.onNodeWithTag(DEVICE_DETAIL_REMOVE_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            advanceUntilIdle()
            assertEquals(listOf("tablet", "tablet"), managementNative.removedSlots)
        }

    /** Repairing a device link requires verified auth when a screen lock is set and proceeds when unenrolled. */
    @Test
    fun repairingDeviceLinkRequiresVerifiedAuthBeforeMutatingMdk() =
        runTest {
            val managementNative = FakeManagementNative()
            val management = deviceManagement(managementNative)
            val authHarness = ScriptedAuthHarness(composeRule.activity)
            val repairing = mutableStateOf(true)
            var repairedCallbacks = 0

            composeRule.setContent {
                WhiteNoiseTheme {
                    LinkedDevicesDialogs(
                        management = management,
                        auth = authHarness.gate,
                        rejectingSlot = null,
                        repairing = repairing.value,
                        onRepaired = { repairedCallbacks++ },
                        onClose = { repairing.value = false },
                    )
                }
            }

            // Enrolled device: confirm repair with forged cipher -> MDK reset is not called.
            composeRule.onNodeWithTag(LINKED_DEVICES_REPAIR_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals(listOf(R.string.devices_repair_auth_title), authHarness.requestedTitles)
            authHarness.deliverForgedSuccess()
            composeRule.waitForIdle()
            advanceUntilIdle()
            assertEquals(0, managementNative.repairCalls)
            assertEquals(0, repairedCallbacks)

            // Enrolled device: reopen dialog, confirm repair with valid PIN/device credential -> MDK reset runs.
            composeRule.runOnIdle { repairing.value = true }
            composeRule.onNodeWithTag(LINKED_DEVICES_REPAIR_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
            composeRule.waitForIdle()
            advanceUntilIdle()
            assertEquals(1, managementNative.repairCalls)
            assertEquals(1, repairedCallbacks)

            // Unenrolled device (no screen lock): confirm repair proceeds directly without demanding a screen lock.
            authHarness.available = false
            composeRule.runOnIdle { repairing.value = true }
            composeRule.onNodeWithTag(LINKED_DEVICES_REPAIR_CONFIRM_TAG).performClick()
            composeRule.waitForIdle()
            advanceUntilIdle()
            assertEquals(2, managementNative.repairCalls)
            assertEquals(2, repairedCallbacks)
        }

    /**
     * Every consent unlock that does not succeed names its own reason in a polite live region and keeps the emoji
     * hidden: cancel, lockout, timeout, an unavailable sensor, a system cancel, a failed key check and a stop that
     * finds the prompt still open, as a dark mode change does (#6219).
     */
    @Test
    fun consentGateNamesEveryUnlockThatDoesNotSucceed() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val harness = ScriptedAuthHarness(composeRule.activity)
        mountConsentGate(lifecycleOwner, harness)
        val locked = string(R.string.app_lock_auth_locked)
        val failures: List<Pair<() -> Unit, String>> =
            listOf(
                { harness.deliverCancel() } to "Unlock was cancelled. Nothing changed.",
                { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT) } to locked,
                { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT) } to
                    string(R.string.app_lock_auth_timed_out),
                { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT) } to locked,
                { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE) } to
                    string(R.string.app_lock_auth_unavailable),
                { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_CANCELED) } to INTERRUPTED,
                { harness.deliverForgedSuccess() } to "Couldn’t confirm the unlock. Try again.",
                { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) } to INTERRUPTED,
            )

        failures.forEach { (fail, reason) ->
            composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
            composeRule.runOnUiThread(fail)
            composeRule.onNode(politeLiveRegionSaying(reason), useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithText("Comparison").assertDoesNotExist()
        }
    }

    /**
     * A prompt cut short because the activity was recreated, as a dark mode change does, still names the interruption
     * on the recreated page, and the old prompt's late success approves nothing (#6219).
     */
    @Test
    fun consentGateKeepsTheReasonWhenTheActivityIsRecreatedDuringThePrompt() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val harness = ScriptedAuthHarness(composeRule.activity)
        val state = mutableStateOf<DeviceLinkPromptStateFfi>(DeviceLinkPromptStateFfi.Comparing(fixtureCode()))
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { ConsentGateUnderTest(lifecycleOwner, harness, state) }

        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }

        composeRule.onNode(politeLiveRegionSaying(INTERRUPTED), useUnmergedTree = true).assertIsDisplayed()
        composeRule.runOnUiThread { harness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC) }
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()
    }

    /**
     * Compare, competing, compare for one request keeps its finished unlock, so the same emoji need no second
     * prompt. Leaving the app still locks the approval again, and the page says why (#6219).
     */
    @Test
    fun consentGateKeepsTheUnlockWhileCompetingRequestsComeAndGo() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val harness = ScriptedAuthHarness(composeRule.activity)
        val state = mutableStateOf<DeviceLinkPromptStateFfi>(DeviceLinkPromptStateFfi.Comparing(fixtureCode()))
        mountConsentGate(lifecycleOwner, harness, state)
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { harness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC) }
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()

        composeRule.runOnIdle { state.value = DeviceLinkPromptStateFfi.CompetingRequests }
        composeRule.onNodeWithText(LOCKED_CONTENT).assertIsDisplayed()
        composeRule.runOnIdle { state.value = DeviceLinkPromptStateFfi.Comparing(fixtureCode()) }
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()
        assertEquals(1, harness.launches)

        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()
        val relocked = "Locked again when White Noise left the screen. Unlock to compare emoji."
        composeRule.onNode(politeLiveRegionSaying(relocked), useUnmergedTree = true).assertIsDisplayed()
    }

    /**
     * Starting a link reports each unlock that does not go through with its own reason: cancel, lockout, timeout, an
     * unavailable sensor, a failed key check and a stop that finds the prompt still open. None starts a link, and a
     * success that arrives after the stop starts nothing either (#6219).
     */
    @Test
    fun startingALinkReportsEveryUnlockThatDoesNotGoThrough() =
        runTest {
            val native = ScriptedDeviceLinkNative()
            val controller =
                DeviceLinkController(ACCOUNT, native).apply {
                    refreshRoster()
                    refreshLink()
                }
            val failures = mutableListOf<CredentialOutcome>()
            val harness = ScriptedAuthHarness(composeRule.activity, onFailed = { failures += it })
            val management = deviceManagement(FakeManagementNative())
            val actions = linkedDevicesActions(this, controller, management, harness.gate) {}
            val attempts: List<Pair<() -> Unit, CredentialOutcome>> =
                listOf(
                    { harness.deliverCancel() } to CredentialOutcome.Cancelled,
                    { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT) } to CredentialOutcome.LockedOut,
                    { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT) } to CredentialOutcome.TimedOut,
                    { harness.deliverError(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE) } to
                        CredentialOutcome.Unavailable,
                    { harness.deliverForgedSuccess() } to CredentialOutcome.Failed,
                    { harness.gate.interrupt() } to CredentialOutcome.Interrupted,
                )

            attempts.forEach { (fail, outcome) ->
                actions.onLinkThisDevice()
                fail()
                advanceUntilIdle()
                assertEquals(outcome, failures.last())
            }
            harness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
            advanceUntilIdle()

            assertEquals(attempts.map { it.second }, failures)
            assertEquals(failures.size, failures.mapNotNull { it.failureMessage }.toSet().size)
            assertEquals(0, native.startCalls)
        }

    /** Every framework prompt error names a reason the user sees, and none allows the action (#6219). */
    @Test
    fun everyPromptErrorNamesAReason() {
        BiometricPrompt::class.java.fields
            .filter { it.name.startsWith("BIOMETRIC_ERROR_") && it.type == Int::class.javaPrimitiveType }
            .forEach { field ->
                val outcome = credentialPromptErrorOutcome(field.getInt(null))
                assertFalse(field.name, outcome.allowsAction)
                assertNotNull(field.name, outcome.failureMessage)
            }
    }

    /** Action gate cancels pending prompts cleanly and rejects late callbacks once ownership ends. */
    @Test
    fun actionGateRejectsLateCallbacksAfterCancelOrOwnershipLoss() {
        var canCommit = true
        val authHarness = ScriptedAuthHarness(composeRule.activity, canCommit = { canCommit })
        var verified = 0

        authHarness.gate.authorize(R.string.link_device_auth_title) { verified++ }
        authHarness.gate.cancel()
        authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
        assertEquals(0, verified)

        authHarness.gate.authorize(R.string.link_device_auth_title) { verified++ }
        canCommit = false
        authHarness.deliverSuccess(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
        assertEquals(0, verified)
    }

    /** Shows [ConsentGateUnderTest] for a request whose state is [state]. */
    private fun mountConsentGate(
        lifecycleOwner: FakeLifecycleOwner,
        harness: ScriptedAuthHarness,
        state: State<DeviceLinkPromptStateFfi> = mutableStateOf(DeviceLinkPromptStateFfi.Comparing(fixtureCode())),
    ) {
        composeRule.setContent { ConsentGateUnderTest(lifecycleOwner, harness, state) }
    }

    /**
     * The approving device's consent gate for one request, owned by [lifecycleOwner] and unlocking through [harness].
     * Its content says "Comparison" only while it may approve, and [LOCKED_CONTENT] while the request is not comparing.
     */
    @Composable
    private fun ConsentGateUnderTest(
        lifecycleOwner: FakeLifecycleOwner,
        harness: ScriptedAuthHarness,
        state: State<DeviceLinkPromptStateFfi>,
    ) {
        WhiteNoiseTheme {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                DeviceLinkConsentGate(
                    prompt = DeviceLinkPromptFfi("prompt-1", null, 1u, state.value),
                    profile = DeviceLinkConsentProfile("Work", "work", null),
                    stillCurrent = { true },
                    onClose = {},
                    onReport = {},
                    createPrompt = { harness.createPromptFor(it) },
                ) { canApprove -> Text(if (canApprove()) "Comparison" else LOCKED_CONTENT) }
            }
        }
    }

    /** The node that announces [text] politely to TalkBack when it appears or changes. */
    private fun politeLiveRegionSaying(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
            hasAnyDescendant(hasText(text))

    /** The English text of [id]. */
    private fun string(id: Int): String = composeRule.activity.getString(id)

    private fun deviceManagement(native: FakeManagementNative): DeviceManagement =
        DeviceManagement(
            devices = LinkedDeviceManagementController(ACCOUNT, native),
            signIns = SignInReviewController(ACCOUNT, FakeSignInNative()),
        )

    private class ScriptedAuthHarness(
        private val activity: Activity,
        private val onFailed: (CredentialOutcome) -> Unit = {},
        private val canCommit: () -> Boolean = { true },
    ) {
        var available: Boolean = true
        var failKeystore: Boolean = false
        val requestedTitles = mutableListOf<Int>()

        /** How many system prompts were shown. */
        var launches = 0
            private set
        private var boundCrypto: BiometricPrompt.CryptoObject? = null
        private var callback: BiometricPrompt.AuthenticationCallback? = null

        fun createPromptFor(host: Activity?): DeviceLinkCredentialPrompt =
            DeviceLinkCredentialPrompt(
                activity = host,
                isDeviceSecure = { available },
                createCipher = {
                    if (failKeystore) error("keystore unavailable") else encryptCipher()
                },
                authenticate = { _, crypto, _, cb ->
                    launches++
                    boundCrypto = crypto
                    callback = cb
                },
            )

        val gate =
            DeviceLinkActionGate(
                createPrompt = { title ->
                    requestedTitles += title
                    createPromptFor(activity)
                },
                canCommit = canCommit,
                onFailed = onFailed,
            )

        fun deliverSuccess(authenticationType: Int) {
            callback!!.onAuthenticationSucceeded(authResult(boundCrypto, authenticationType))
        }

        fun deliverForgedSuccess() {
            callback!!.onAuthenticationSucceeded(
                authResult(
                    BiometricPrompt.CryptoObject(encryptCipher()),
                    BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                ),
            )
        }

        fun deliverCancel() {
            deliverError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED)
        }

        /** Ends the last prompt with the framework's [errorCode]. */
        fun deliverError(errorCode: Int) {
            callback!!.onAuthenticationError(errorCode, "error $errorCode")
        }
    }

    private class FakeManagementNative : LinkedDeviceManagementNative {
        val removedSlots = mutableListOf<String>()
        var repairCalls = 0

        override suspend fun renameLinkedDevice(
            accountRef: String,
            slotIdHex: String,
            label: String,
        ) = Unit

        override suspend fun updateLinkedDeviceSettings(
            accountRef: String,
            slotIdHex: String,
            patch: LinkedDeviceSettingsPatch,
        ) = Unit

        override suspend fun removeLinkedDevice(
            accountRef: String,
            slotIdHex: String,
        ) {
            removedSlots += slotIdHex
        }

        override suspend fun removedDeviceLeftoverChats(accountRef: String): UInt = 0u

        override suspend fun chatsClosedToLinkedDevices(accountRef: String) = emptyList<ChatClosedToLinkedDevicesFfi>()

        override suspend fun keyPackageRefreshOverdue(accountRef: String): Boolean = false

        override suspend fun repairNeedsConfirmation(accountRef: String): Boolean = false

        override suspend fun resetDeviceGroupForRepair(accountRef: String) {
            repairCalls++
        }
    }

    private class FakeSignInNative : SignInReviewNative {
        override suspend fun unrecognizedSignIns(accountRef: String): List<UnrecognizedSignInFfi> = emptyList()

        override suspend fun checkSignIns(accountRef: String): List<UnrecognizedSignInFfi> = emptyList()

        override suspend fun answerSignIn(
            accountRef: String,
            slotIdHex: String,
            response: SignInResponseFfi,
        ) = Unit

        override suspend fun compromiseWarning(accountRef: String): List<CompromiseWarningItemFfi> = emptyList()

        override suspend fun dismissCompromiseWarning(accountRef: String) = Unit

        override suspend fun startedFresh(accountRef: String): Boolean = false

        override suspend fun startFresh(accountRef: String) = Unit
    }

    private class FakeLifecycleOwner(
        initialState: Lifecycle.State,
    ) : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = initialState }

        override val lifecycle: Lifecycle get() = registry

        fun handleEvent(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }

    private companion object {
        const val ACCOUNT = "npub-test"
        const val LOCKED_CONTENT = "Comparison locked"
        const val INTERRUPTED = "Unlock was interrupted. Try again."
        const val AUTH_GATE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkAuthGate.kt"
        const val CONSENT = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkConsent.kt"
        const val DEVICE_LINK_OFFER = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkOffer.kt"
        const val LINKED_DEVICES_ROUTE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesRoute.kt"
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        fun encryptCipher(): Cipher {
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        }

        fun authResult(
            crypto: BiometricPrompt.CryptoObject?,
            authenticationType: Int,
        ): BiometricPrompt.AuthenticationResult =
            BiometricPrompt.AuthenticationResult::class.java
                .getDeclaredConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .newInstance(crypto, authenticationType)
    }
}
