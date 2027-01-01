package dev.ipf.whitenoise.android.ui.devices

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher

/**
 * App Lock hides the approving device's request while White Noise is away. The consent page's explanation of the
 * last unlock comes back with the same request, and only with it, while the unlock itself never does (#6219).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class DeviceLinkApprovalLockNotesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val lifecycle = ScriptedLifecycleOwner()
    private val prompts = ScriptedConsentPrompts()
    private val blocked = mutableStateOf(false)
    private val request = mutableStateOf(DeviceLinkRequest(ACCOUNT, PROMPT, 0L))

    /**
     * Home during the prompt cancels it before White Noise stops, then App Lock hides the request. After the unlock
     * the same request still says why nothing changed, and approving it needs a new prompt.
     */
    @Test
    fun aCancelledUnlockIsStillExplainedAfterAppLockHidesTheRequest() {
        mount()
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { prompts.cancel() }
        composeRule.onNodeWithText(CANCELLED).assertIsDisplayed()

        hideWithAppLockAndReturn()

        composeRule.onNodeWithText(CANCELLED).assertIsDisplayed()
        composeRule.onNodeWithText(COMPARISON).assertDoesNotExist()
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnIdle { assertEquals(2, prompts.launches) }
    }

    /**
     * An approval unlocked before White Noise left is locked again, and after App Lock the page still says so. The
     * emoji stay hidden until a new unlock.
     */
    @Test
    fun theLockedAgainNoteSurvivesAppLockButTheUnlockDoesNot() {
        prompts.secure = false
        mount()
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.onNodeWithText(COMPARISON).assertIsDisplayed()

        hideWithAppLockAndReturn()

        composeRule.onNodeWithText(COMPARISON).assertDoesNotExist()
        composeRule.onNodeWithText(RELOCKED).assertIsDisplayed()
    }

    /** A note kept for one request is not shown for another request or for the same prompt on another account. */
    @Test
    fun aKeptNoteIsDroppedForAnotherRequestOrAccount() {
        mount()
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.runOnUiThread { prompts.cancel() }
        composeRule.onNodeWithText(CANCELLED).assertIsDisplayed()

        listOf(DeviceLinkRequest(ACCOUNT, "prompt-2", 0L), DeviceLinkRequest("other-account", PROMPT, 0L)).forEach {
            composeRule.runOnIdle { blocked.value = true }
            composeRule.runOnIdle {
                request.value = it
                blocked.value = false
            }
            composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed()
            composeRule.onNodeWithText(CANCELLED).assertDoesNotExist()
        }
    }

    /** Leaves the app, so App Lock hides the request, then comes back and unlocks the app. */
    private fun hideWithAppLockAndReturn() {
        composeRule.runOnUiThread { lifecycle.handleEvent(Lifecycle.Event.ON_STOP) }
        composeRule.runOnIdle { blocked.value = true }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertDoesNotExist()
        composeRule.runOnUiThread { lifecycle.handleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.runOnIdle { blocked.value = false }
    }

    /** The approving device's consent gate for [request] under the request host's lock, as the host draws it. */
    private fun mount() {
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    DeviceLinkApprovalGate(1, request.value, blocked.value) { _, notes ->
                        val state = DeviceLinkPromptStateFfi.Comparing(fixtureCode())
                        DeviceLinkConsentGate(
                            prompt = DeviceLinkPromptFfi(request.value.promptId, null, 1u, state),
                            profile = DeviceLinkConsentProfile("Work", "work", null),
                            stillCurrent = { true },
                            onClose = {},
                            onReport = {},
                            notes = notes,
                            createPrompt = prompts::create,
                        ) { canApprove -> Text(if (canApprove()) COMPARISON else "$COMPARISON locked") }
                    }
                }
            }
        }
    }

    /** System unlock prompts the test ends. With [secure] false the phone has no screen lock, so each unlocks. */
    private class ScriptedConsentPrompts {
        var secure = true

        /** How many system prompts were shown. */
        var launches = 0
            private set
        private var callback: BiometricPrompt.AuthenticationCallback? = null

        /** A prompt for [host] whose system dialog this harness stands in for. */
        fun create(host: Activity?) =
            DeviceLinkCredentialPrompt(
                activity = host,
                isDeviceSecure = { secure },
                createCipher = { Cipher.getInstance("AES/GCM/NoPadding") },
                authenticate = { _, _, _, prompt ->
                    launches++
                    callback = prompt
                },
            )

        /** Ends the last prompt as Android does on Home or the Cancel button. */
        fun cancel() {
            callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancelled")
        }
    }

    /** A lifecycle the test moves by hand, standing in for the activity's. */
    private class ScriptedLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

        override val lifecycle: Lifecycle get() = registry

        /** Moves the lifecycle through [event]. */
        fun handleEvent(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }

    private companion object {
        const val ACCOUNT = "npub-test"
        const val PROMPT = "prompt-1"
        const val COMPARISON = "Comparison"
        const val CANCELLED = "Unlock was cancelled. Nothing changed."
        const val RELOCKED = "Locked again when White Noise left the screen. Unlock to compare emoji."
    }
}
