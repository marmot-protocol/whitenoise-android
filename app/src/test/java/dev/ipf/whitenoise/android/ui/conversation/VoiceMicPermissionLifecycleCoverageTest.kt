package dev.ipf.whitenoise.android.ui.conversation

import android.Manifest
import android.content.ActivityNotFoundException
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import dev.ipf.whitenoise.android.mainMotionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Invariant gate for voice-note microphone permission recovery (#5597):
 * - A denied request clears its in-flight flag so a later tap in the same composer retries.
 * - Overlapping taps while a prompt is already open never launch a second dialog.
 * - A launch failure clears its in-flight flag and reports recovery guidance.
 * - Once Android stops showing rationale (permanent denial), subsequent taps show Settings
 *   recovery guidance until permission is granted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceMicPermissionLifecycleCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    /** Verifies ConversationVoiceCapture delegates permission gating to the shared lifecycle helper. */
    @Test
    fun conversationVoiceCaptureRoutesThroughSharedPermissionLifecycleGate() {
        val captureSource = mainMotionSource("ui/conversation/ConversationVoiceCapture.kt")
        assertTrue(
            "ConversationVoiceCapture must use rememberVoiceMicPermissionGate",
            "rememberVoiceMicPermissionGate(" in captureSource,
        )
        assertFalse(
            "ConversationVoiceCapture must not retain an unresettable composer-local permission latch",
            "voiceMicPermissionRequested" in captureSource,
        )
    }

    /** Denying once clears in-flight state so a retry in the same composer re-prompts and succeeds. */
    @Test
    fun deniedRequestClearsInFlightAndAllowsRetryToSucceedInSameComposer() {
        val fixture = PermissionGateFixture(composeRule)
        fixture.mount()

        // First tap requests permission.
        assertFalse(fixture.tapRecord())
        assertEquals(1, fixture.registry.launchCount)
        assertEquals(Manifest.permission.RECORD_AUDIO, fixture.registry.lastInput)

        // Overlapping tap while dialog is open does not fire a second dialog.
        assertFalse(fixture.tapRecord())
        assertEquals(1, fixture.registry.launchCount)

        // User denies while Android can still show the prompt.
        fixture.canShowRationale = true
        fixture.deliverResult(granted = false)
        assertEquals(1, fixture.retryableDenials)
        assertEquals(0, fixture.settingsGuidanceCount)

        // Second tap in the same composer retries the permission prompt.
        assertFalse(fixture.tapRecord())
        assertEquals(2, fixture.registry.launchCount)

        // User grants permission on retry; subsequent tap immediately permits recording.
        fixture.hasPermission = true
        fixture.deliverResult(granted = true)
        assertEquals(1, fixture.retryableDenials)
        assertTrue(fixture.tapRecord())
        assertEquals(2, fixture.registry.launchCount)
    }

    /** Permanent denial (rationale false) shows Settings guidance on the denial and on later taps. */
    @Test
    fun permanentDenialShowsSettingsGuidanceUntilPermissionIsGranted() {
        val fixture = PermissionGateFixture(composeRule)
        fixture.canShowRationale = false
        fixture.mount()

        assertFalse(fixture.tapRecord())
        assertEquals(1, fixture.registry.launchCount)

        // Android denies with shouldShowRequestPermissionRationale == false.
        fixture.deliverResult(granted = false)
        assertEquals(0, fixture.retryableDenials)
        assertEquals(1, fixture.settingsGuidanceCount)

        // Later tap while still permanently denied guides the user to Settings without silent deadlock.
        assertFalse(fixture.tapRecord())
        assertEquals(1, fixture.registry.launchCount)
        assertEquals(2, fixture.settingsGuidanceCount)

        // Once the user enables microphone access in Settings, recording works immediately in the same chat.
        fixture.hasPermission = true
        assertTrue(fixture.tapRecord())
        assertEquals(2, fixture.settingsGuidanceCount)
    }

    /** A missing permission handler clears in-flight state, shows guidance, and allows a later retry. */
    @Test
    fun launchFailureClearsInFlightAndAllowsSubsequentRetry() {
        val fixture = PermissionGateFixture(composeRule)
        fixture.registry.failNextLaunches = 1
        fixture.mount()

        assertFalse(fixture.tapRecord())
        assertEquals(1, fixture.registry.launchCount)
        assertEquals(1, fixture.settingsGuidanceCount)

        // Next tap is not stuck in flight and launches cleanly.
        assertFalse(fixture.tapRecord())
        assertEquals(2, fixture.registry.launchCount)
        fixture.hasPermission = true
        fixture.deliverResult(granted = true)
        assertTrue(fixture.tapRecord())
    }
}

private class PermissionGateFixture(
    private val composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
) {
    val registry = MicPermissionRegistry()
    var hasPermission = false
    var canShowRationale = true
    var retryableDenials = 0
    var settingsGuidanceCount = 0
    private var gate: (() -> Boolean)? = null

    fun mount() {
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                gate =
                    rememberVoiceMicPermissionGate(
                        hasPermission = { hasPermission },
                        canShowRationale = { canShowRationale },
                        onDeniedRetryable = { retryableDenials += 1 },
                        onDeniedOpenSettings = { settingsGuidanceCount += 1 },
                    )
            }
        }
    }

    fun tapRecord(): Boolean {
        var allowed = false
        composeRule.runOnIdle { allowed = checkNotNull(gate).invoke() }
        composeRule.waitForIdle()
        return allowed
    }

    fun deliverResult(granted: Boolean) {
        composeRule.runOnIdle { registry.dispatchResult(registry.lastRequestCode, granted) }
        composeRule.waitForIdle()
    }
}

private class MicPermissionRegistry :
    ActivityResultRegistry(),
    ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    var lastRequestCode = 0
    var launchCount = 0
    var lastInput: Any? = null
    var failNextLaunches = 0

    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        lastRequestCode = requestCode
        launchCount += 1
        lastInput = input
        if (failNextLaunches > 0) {
            failNextLaunches -= 1
            throw ActivityNotFoundException("No permission controller available")
        }
    }
}
