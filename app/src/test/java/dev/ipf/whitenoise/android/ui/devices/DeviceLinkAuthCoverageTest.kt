package dev.ipf.whitenoise.android.ui.devices

import android.Manifest
import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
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
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.DeviceLinkChoices
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.DeviceLinkNative
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementController
import dev.ipf.whitenoise.android.state.LinkedDeviceManagementNative
import dev.ipf.whitenoise.android.state.LinkedDeviceSettingsPatch
import dev.ipf.whitenoise.android.state.SignInReviewController
import dev.ipf.whitenoise.android.state.SignInReviewNative
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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

/** Verifies Keystore-bound authentication for linking, moving, removing and repairing devices. */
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
        assertTrue("Lifecycle.Event.ON_STOP" in rememberFn)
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
        assertTrue("onStartNewLink = { authorizeDeviceLinkStart(" in offerSteps)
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
        val actionFailed = composeRule.activity.getString(R.string.link_device_action_failed)
        composeRule.onNodeWithText(actionFailed).assertIsDisplayed()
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
            val native = FakeDeviceLinkNative()
            val controller =
                DeviceLinkController(ACCOUNT, native).apply {
                    refreshRoster()
                    refreshLink()
                }
            val opened = mutableListOf<LinkedDevicesPage>()
            var unavailableCount = 0
            val authHarness = ScriptedAuthHarness(composeRule.activity, onUnavailable = { unavailableCount++ })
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
            assertEquals(1, unavailableCount)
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
                FakeDeviceLinkNative().apply {
                    devices = listOf(ffiDevice("self", isThisDevice = true), ffiDevice("tablet", isThisDevice = false))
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
            var unavailableCount = 0
            val authHarness = ScriptedAuthHarness(composeRule.activity, onUnavailable = { unavailableCount++ })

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
            assertEquals(1, unavailableCount)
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
                        mine = emptySet(),
                        linkHere = false,
                        reviewingSlot = null,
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

    private fun mountConsentGate(
        lifecycleOwner: FakeLifecycleOwner,
        harness: ScriptedAuthHarness,
    ) {
        val appLock = UiOtherFixtures.appState(composeRule.activity, null).appLock
        val prompt =
            DeviceLinkPromptFfi(
                promptId = "prompt-1",
                slotIdHex = null,
                requestedAt = 1u,
                state = DeviceLinkPromptStateFfi.Comparing(fixtureCode()),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    DeviceLinkConsentGate(
                        appLock = appLock,
                        prompt = prompt,
                        profile = DeviceLinkConsentProfile("Work", "work", null),
                        stillCurrent = { true },
                        onClose = {},
                        onReport = {},
                        createPrompt = { harness.createPromptFor(it) },
                    ) { Text("Comparison") }
                }
            }
        }
    }

    private fun deviceManagement(native: FakeManagementNative): DeviceManagement =
        DeviceManagement(
            devices = LinkedDeviceManagementController(ACCOUNT, native),
            signIns = SignInReviewController(ACCOUNT, FakeSignInNative()),
        )

    private class ScriptedAuthHarness(
        private val activity: Activity,
        private val onUnavailable: () -> Unit = {},
        private val canCommit: () -> Boolean = { true },
    ) {
        var available: Boolean = true
        var failKeystore: Boolean = false
        val requestedTitles = mutableListOf<Int>()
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
                onUnavailable = onUnavailable,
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
            callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancelled")
        }
    }

    private class FakeDeviceLinkNative : DeviceLinkNative {
        var startCalls = 0
        var snapshot = DeviceLinkSnapshotFfi(null, emptyList(), emptyList(), false)
        var devices = listOf(ffiDevice("self", isThisDevice = true))

        override suspend fun deviceLinkSnapshot(accountRef: String) = snapshot

        override suspend fun linkedDevices(accountRef: String) = devices

        override suspend fun startDeviceLink(accountRef: String): DeviceLinkSnapshotFfi {
            startCalls++
            return snapshot
        }

        override suspend fun confirmDeviceLinkMatch(accountRef: String) = snapshot

        override suspend fun cancelDeviceLink(accountRef: String) = snapshot

        override suspend fun linkDevice(
            accountRef: String,
            promptId: String,
            choices: DeviceLinkChoices,
        ) = snapshot

        override suspend fun declineDeviceLink(
            accountRef: String,
            promptId: String,
        ) = snapshot

        override suspend fun dismissDeviceGroupMoveSibling(
            accountRef: String,
            moveId: String,
            slotIdHex: String,
        ) = snapshot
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
        const val AUTH_GATE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkAuthGate.kt"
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

        fun ffiDevice(
            slot: String,
            isThisDevice: Boolean,
        ) = LinkedDeviceFfi(
            slotIdHex = slot,
            isThisDevice = isThisDevice,
            label = if (isThisDevice) "Pixel" else "Tablet",
            client = "White Noise",
            platform = "Android",
            linkedAt = 1u,
            linkedBySlotIdHex = null,
            status = LinkedDeviceStatusFfi.ACTIVE,
            addToAllChats = true,
            bringHistory = true,
            keepWhileInactive = false,
            lastActiveAt = null,
            inactive = false,
            removalPending = false,
        )
    }
}
