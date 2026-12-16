package dev.ipf.whitenoise.android.ui.common

import android.Manifest
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.HistoryBackupsState
import dev.ipf.whitenoise.android.state.RecoveryWordsSetup
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentQuestionCard
import dev.ipf.whitenoise.android.ui.settings.HistoryBackupsActions
import dev.ipf.whitenoise.android.ui.settings.RECOVERY_WORDS_REVEAL_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.ui.settings.RecoveryWordsSetupContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies secret-surface protections: reference-counted autofill/accessibility hiding, activity-window obscured-touch
 * rejection, recovery-word auto-hide on stop and timeout, and secret-surface / release-log coverage invariants.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecretSurfaceHardeningTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Nested secret surfaces keep autofill exclusion active until the last surface disposes, then restore it. */
    @Test
    fun secretSurfaceProtectionIsReferenceCountedAcrossNestedSurfaces() {
        var outer by mutableStateOf(true)
        var inner by mutableStateOf(true)
        lateinit var hostView: View

        composeRule.setContent {
            val view = LocalView.current
            hostView = view.parent as? View ?: view
            if (outer) {
                SecretSurfaceProtection()
                if (inner) {
                    SecretSurfaceProtection()
                }
            }
            Box(Modifier)
        }

        composeRule.runOnIdle {
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, hostView.importantForAutofill)
        }

        inner = false
        composeRule.runOnIdle {
            assertEquals(
                "disposing an inner surface must not strip outer protection",
                View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                hostView.importantForAutofill,
            )
        }

        outer = false
        composeRule.runOnIdle {
            assertFalse(hostView.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        }
    }

    /** Every default method on [Window.Callback] is forwarded explicitly by [ObscuredTouchGuard]. */
    @Test
    fun obscuredTouchGuardForwardsEveryDefaultWindowCallbackMethod() {
        val declared =
            ObscuredTouchGuard::class.java.declaredMethods
                .map { it.name to it.parameterTypes.toList() }
                .toSet()
        val missing =
            Window.Callback::class.java.methods
                .filter { it.isDefault }
                .filterNot { (it.name to it.parameterTypes.toList()) in declared }
                .map { it.name }
        assertEquals(emptyList<String>(), missing)
    }

    /** ProtectDialogInput blocks obscured/mid-gesture touches before the delegate, warns repeatedly, and restores. */
    @Test
    fun protectDialogInputRejectsObscuredTouchesOnActivityWindow() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val window = composeRule.activity.window
        val original = window.callback
        val recorded = mutableListOf<Int>()
        val recorder = RecordingWindowCallback(original) { recorded += it.actionMasked }
        composeRule.runOnUiThread { window.callback = recorder }
        var mounted by mutableStateOf(true)
        var capturedSnackbar: SnackbarHostState? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                if (mounted) {
                    ProtectDialogInput { snackbar ->
                        capturedSnackbar = snackbar
                        WhiteNoiseSnackbarHost(snackbar)
                        Text("Protected")
                    }
                }
            }
        }
        val warning = composeRule.activity.getString(R.string.link_touch_blocked)

        composeRule.runOnIdle {
            assertTrue(window.hasHideOverlayWindowsFlag())
            assertTrue(window.callback is ObscuredTouchGuard)
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
            assertEquals(emptyList<Int>(), recorded)
            // Mid-gesture obscuration delivers ACTION_CANCEL instead of the obscured move.
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, flags = 0)
            window.dispatchSyntheticTouch(MotionEvent.ACTION_MOVE, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, flags = 0)
            assertEquals(
                listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_DOWN),
                recorded,
            )
        }
        composeRule.onNodeWithText(warning).assertIsDisplayed()

        // Dismissing the snackbar allows a subsequent obscured touch to warn again.
        composeRule.runOnIdle { capturedSnackbar?.currentSnackbarData?.dismiss() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(warning).assertDoesNotExist()
        composeRule.runOnIdle {
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        }
        composeRule.onNodeWithText(warning).assertIsDisplayed()

        mounted = false
        composeRule.runOnIdle {
            assertFalse(window.hasHideOverlayWindowsFlag())
            assertSame(recorder, window.callback)
        }
    }

    /** Nested ProtectDialogInput retains overlay hiding and touch blocking across both disposal orders. */
    @Test
    fun protectDialogInputIsReferenceCountedAcrossNestedSurfaces() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val window = composeRule.activity.window
        val recorded = mutableListOf<Int>()
        val recorder = RecordingWindowCallback(window.callback) { recorded += it.actionMasked }
        composeRule.runOnUiThread { window.callback = recorder }
        var first by mutableStateOf(true)
        var second by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                if (first) ProtectDialogInput { Text("First") }
                if (second) ProtectDialogInput { Text("Second") }
            }
        }

        // Inner/second disposes first: first still holds both overlay hiding and obscured-touch blocking.
        composeRule.runOnIdle { assertTrue(window.hasHideOverlayWindowsFlag()) }
        second = false
        composeRule.runOnIdle {
            assertTrue(window.hasHideOverlayWindowsFlag())
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            assertEquals(emptyList<Int>(), recorded)
        }
        // Re-mount second, then dispose first (outer-first order): second still holds protection.
        second = true
        composeRule.waitForIdle()
        first = false
        composeRule.runOnIdle {
            assertTrue(window.hasHideOverlayWindowsFlag())
            window.dispatchSyntheticTouch(MotionEvent.ACTION_DOWN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
            assertEquals(emptyList<Int>(), recorded)
        }
        second = false
        composeRule.runOnIdle {
            assertFalse(window.hasHideOverlayWindowsFlag())
            assertSame(recorder, window.callback)
        }
    }

    /** WindowSecureFlag applies FLAG_SECURE to both Compose Dialog and Activity windows even when chat shots are on. */
    @Test
    fun windowSecureFlagProtectsComposeDialogWindowWhenActivityAllowsScreenshots() {
        var showDialog by mutableStateOf(true)
        var capturedDialogWindow: Window? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                if (showDialog) {
                    Dialog(onDismissRequest = { showDialog = false }) {
                        capturedDialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
                        SecureSecretSurface()
                        Text("Link Code")
                    }
                }
            }
        }

        composeRule.runOnIdle {
            val activityWindow = composeRule.activity.window
            val dialogWindow = checkNotNull(capturedDialogWindow)
            assertTrue(
                "Compose Dialog secret surface must set FLAG_SECURE on its own Window",
                (dialogWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
            assertTrue(
                "Compose Dialog secret surface must also retain FLAG_SECURE on the host Activity Window",
                (activityWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
        }

        showDialog = false
        composeRule.runOnIdle {
            val activityWindow = composeRule.activity.window
            val dialogWindow = checkNotNull(capturedDialogWindow)
            assertEquals(0, dialogWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals(0, activityWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** Leaving a secret child step inside an already-secure Dialog preserves FLAG_SECURE on the open dialog (#5130). */
    @Test
    fun windowSecureFlagPreservesAlreadySecureDialogWindowWhenChildHoldDisposes() {
        var showChildSecret by mutableStateOf(true)
        var capturedDialogWindow: Window? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                WindowSecureFlag(enabled = true)
                Dialog(
                    onDismissRequest = {},
                    properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                ) {
                    capturedDialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
                    if (showChildSecret) {
                        SecureSecretSurface()
                        Text("Link Code")
                    } else {
                        Text("Devices Roster")
                    }
                }
            }
        }

        composeRule.runOnIdle {
            val dialogWindow = checkNotNull(capturedDialogWindow)
            assertTrue((dialogWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
            assertTrue((composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        }

        showChildSecret = false
        composeRule.runOnIdle {
            val dialogWindow = checkNotNull(capturedDialogWindow)
            assertTrue(
                "disposing the last child hold must not strip FLAG_SECURE from an already-secure dialog",
                (dialogWindow.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
            assertTrue(
                "host activity must retain its own FLAG_SECURE hold",
                (composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
            )
        }
    }

    /** Revealed recovery words hide automatically on Lifecycle.Event.ON_STOP and after the inactivity timeout. */
    @Test
    fun revealedRecoveryWordsAutoHideOnStopAndAfterInactivityTimeout() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val setup =
            RecoveryWordsSetup(
                words = List(12) { index -> "secretword${index + 1}" },
                confirmPositions = listOf(1, 2),
                confirming = false,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    RecoveryWordsSetupContent(
                        setup = setup,
                        state = HistoryBackupsState(),
                        actions = HistoryBackupsActions(onRevealWords = { it() }),
                    )
                }
            }
        }

        composeRule.onNodeWithText("secretword1").assertDoesNotExist()
        composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
        composeRule.onNodeWithText("secretword1").assertIsDisplayed()

        // Backgrounding immediately hides revealed recovery words.
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secretword1").assertDoesNotExist()

        // Re-revealing hides automatically once the inactivity timeout elapses.
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
        composeRule.onNodeWithText("secretword1").assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(RECOVERY_WORDS_REVEAL_TIMEOUT_MILLIS + 100L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("secretword1").assertDoesNotExist()
    }

    /** Secret-bearing screens and dialogs keep window-secure, secret-surface, and input protections. */
    @Test
    fun secretSurfacesRetainRequiredHardeningProtections() {
        val offerSteps = appModuleSource(DEVICE_LINK_OFFER).functionBody("DeviceLinkOfferSteps")
        assertTrue("SecureFlagPolicy.SecureOn" in offerSteps)
        assertTrue("ProtectDialogInput" in offerSteps)

        val linkRoute = appModuleSource(LINKED_DEVICES_ROUTE).functionBody("LinkThisDeviceRoute")
        assertTrue("SecureSecretSurface()" in linkRoute)
        assertTrue("ProtectDialogInput" in linkRoute)

        val accountKeysBody = appModuleSource(ACCOUNT_KEYS).functionBody("AccountKeysScreen")
        assertTrue("SecureSecretSurface()" in accountKeysBody)
        assertTrue("ProtectDialogInput" in accountKeysBody)
        val signInBody = appModuleSource(SIGN_IN).functionBody("SignInContent")
        assertTrue("SecureSecretSurface()" in signInBody)
        assertTrue("ProtectDialogInput" in signInBody)
        val historyBackups = appModuleSource(HISTORY_BACKUPS)
        assertTrue("ProtectDialogInput" in historyBackups.functionBody("HistoryBackupsScreen"))
        assertTrue("ProtectDialogInput" in historyBackups.functionBody("HistoryBackupsContent"))
        assertTrue("SecureSecretSurface()" in appModuleSource(REMOTE_SIGNER).functionBody("RemoteSignerScreen"))
        assertTrue("SecureSecretSurface()" in appModuleSource(ADD_IDENTITY).functionBody("AddIdentitySheet"))
        val addContent = appModuleSource(ADD_ACCOUNT_CONTENT).functionBody("AddAccountSheetContent")
        assertTrue("SecretSurfaceProtection()" in addContent)

        val dialogs = appModuleSource(ACCOUNT_KEYS_DIALOGS)
        assertTrue("SecureFlagPolicy.SecureOn" in dialogs.functionBody("RawExportDialog"))
        assertTrue("ProtectedDialogTitle" in dialogs.functionBody("RawExportDialog"))
        assertTrue("SecureFlagPolicy.SecureOn" in dialogs.functionBody("ExportPasswordDialog"))
        assertTrue("ProtectedDialogTitle" in dialogs.functionBody("ExportPasswordDialog"))
        assertTrue("SecureFlagPolicy.SecureOn" in dialogs.functionBody("EncryptedBackupResultDialog"))
        assertTrue("ProtectedDialogTitle" in dialogs.functionBody("EncryptedBackupResultDialog"))
        assertTrue("SecretSurfaceProtection()" in dialogs.functionBody("ExportPasswordFields"))
        assertTrue("SecretSurfaceProtection()" in dialogs.functionBody("EncryptedBackupResultBody"))

        val questionCard = appModuleSource(AGENT_QUESTION_CARD)
        val cardBody = questionCard.functionBody("AgentQuestionCard")
        assertTrue("if (mode.hasSecretTextInput) SecureSecretSurface()" in cardBody)
        assertTrue("TextObfuscationMode.Hidden" in questionCard.functionBody("AgentAskedTextField"))
        val questionSend = appModuleSource(AGENT_QUESTION_SEND).functionBody("rememberQuestionFields")
        assertTrue("Lifecycle.Event.ON_STOP" in questionSend)
        assertTrue("onDispose" in questionSend)
        assertTrue("clearSecretText()" in appModuleSource(AGENT_QUESTION_SEND))
    }

    /** Secret agent question cards hold FLAG_SECURE + autofill exclusion and clear typed secrets on ON_STOP/dispose. */
    @Test
    fun secretAgentQuestionCardProtectsSurfaceAndClearsSecretInputOnStopAndDispose() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        var mounted by mutableStateOf(true)
        var sentSecret: String? = null
        lateinit var hostView: View
        val actions =
            AgentItemActions(
                agentName = "Agent",
                enabled = true,
                secretAnswers = true,
                onSendSecret = { request, onAdmitted ->
                    sentSecret = (request as AgentRequest.Questions).answers.single().text
                    onAdmitted(true)
                    true
                },
            )
        composeRule.setContent {
            val view = LocalView.current
            hostView = view.parent as? View ?: view
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    if (mounted) AgentQuestionCard(item = secretQuestionItem(), actions = actions)
                }
            }
        }
        val sendLabel = composeRule.activity.getString(R.string.agent_question_send)
        composeRule.runOnIdle {
            assertTrue(composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, hostView.importantForAutofill)
        }
        composeRule.onNode(hasSetTextAction()).performTextInput("top-secret-token")
        composeRule.onNodeWithText(sendLabel).performClick()
        composeRule.runOnIdle { assertEquals("top-secret-token", sentSecret) }

        sentSecret = null
        composeRule.onNode(hasSetTextAction()).performTextInput("second-secret")
        composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(sendLabel).performClick()
        composeRule.runOnIdle { assertEquals(null, sentSecret) }

        mounted = false
        composeRule.runOnIdle {
            assertFalse(composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(hostView.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        }
    }

    /** Waiting secret questions without a rendered secret text input leave FLAG_SECURE and autofill untouched. */
    @Test
    fun blockedOrChoiceOnlySecretAgentQuestionCardLeavesSecureSurfaceUntouched() {
        var secretAnswers by mutableStateOf(false)
        var allowText by mutableStateOf(true)
        lateinit var hostView: View
        composeRule.setContent {
            val view = LocalView.current
            hostView = view.parent as? View ?: view
            WhiteNoiseTheme {
                AgentQuestionCard(
                    item = secretQuestionItem(allowText = allowText),
                    actions =
                        AgentItemActions(
                            agentName = "Agent",
                            enabled = true,
                            secretAnswers = secretAnswers,
                        ),
                )
            }
        }
        composeRule.runOnIdle {
            assertFalse(composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(hostView.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        }
        secretAnswers = true
        allowText = false
        composeRule.runOnIdle {
            assertFalse(composeRule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertFalse(hostView.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
        }
    }

    private fun secretQuestionItem(allowText: Boolean = true): AgentItem =
        AgentItem(
            rowId = "row-secret-q",
            agentPubkeyHex = "aa".repeat(32),
            version = 1L,
            state = AgentItemState.Waiting,
            title = "API Key",
            text = "Enter API key",
            itemId = "item-secret-q",
            session = "sess-1",
            turn = "turn-1",
            body =
                AgentItemBody.Question(
                    answerViaMessage = false,
                    questions =
                        listOf(
                            AgentQuestion(
                                id = "q-secret",
                                header = "Credentials",
                                text = "Enter token",
                                options = emptyList(),
                                multiple = false,
                                allowText = allowText,
                                secret = true,
                            ),
                        ),
                    answers = null,
                ),
        )

    /** Installer handoff warning logs never pass exception throwables outside BuildConfig.DEBUG. */
    @Test
    fun installerHandoffLogsGuardThrowablesBehindBuildConfigDebug() {
        val effectBody = appModuleSource(INSTALLER_EFFECT).functionBody("reportInstallerDispatch")
        assertTrue("if (BuildConfig.DEBUG)" in effectBody)
        assertTrue("Log.w(INSTALLER_HANDOFF_TAG, \"installer_handoff_launch_failed\")" in effectBody)

        val storeBody = appModuleSource(INSTALLER_RECORD_STORE).substringAfter("recoverFromSecurityFailure")
        assertTrue("if (BuildConfig.DEBUG)" in storeBody)
        assertTrue(
            "Log.w(TAG, \"attachment secure store was reset after a cryptographic failure\")" in storeBody,
        )
    }

    private fun Window.dispatchSyntheticTouch(
        action: Int,
        flags: Int,
    ) {
        val now = SystemClock.uptimeMillis()
        val pointer = MotionEvent.PointerProperties().apply { id = 0 }
        val coords =
            MotionEvent.PointerCoords().apply {
                x = 10f
                y = 10f
            }
        val event =
            MotionEvent.obtain(
                now,
                now,
                action,
                1,
                arrayOf(pointer),
                arrayOf(coords),
                0,
                0,
                1f,
                1f,
                0,
                0,
                0,
                flags,
            )
        try {
            callback.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun Window.hasHideOverlayWindowsFlag(): Boolean {
        val lpClass = WindowManager.LayoutParams::class.java
        val privateFlags = lpClass.getField("privateFlags").getInt(attributes)
        val flag = lpClass.getField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").getInt(null)
        return (privateFlags and flag) != 0
    }

    private class RecordingWindowCallback(
        private val delegate: Window.Callback,
        private val onTouch: (MotionEvent) -> Unit,
    ) : Window.Callback by delegate {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            onTouch(event)
            return delegate.dispatchTouchEvent(event)
        }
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
        const val DEVICE_LINK_OFFER = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkOffer.kt"
        const val LINKED_DEVICES_ROUTE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesRoute.kt"
        const val ACCOUNT_KEYS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysScreen.kt"
        const val ACCOUNT_KEYS_DIALOGS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysDialogs.kt"
        const val HISTORY_BACKUPS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/HistoryBackupsScreen.kt"
        const val SIGN_IN = "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/SignInScreen.kt"
        const val REMOTE_SIGNER =
            "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/remotesigner/RemoteSignerScreen.kt"
        const val ADD_IDENTITY = "src/main/java/dev/ipf/whitenoise/android/ui/profile/AddIdentitySheet.kt"
        const val ADD_ACCOUNT_CONTENT = "src/main/java/dev/ipf/whitenoise/android/ui/profile/AddAccountSheetContent.kt"
        const val AGENT_QUESTION_CARD =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionCard.kt"
        const val AGENT_QUESTION_SEND =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentQuestionSend.kt"
        const val INSTALLER_EFFECT =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentInstallerHandoffEffect.kt"
        const val INSTALLER_RECORD_STORE =
            "src/main/java/dev/ipf/whitenoise/android/state/AttachmentInstallerHandoffRecordStore.kt"
    }
}
