package dev.ipf.whitenoise.android.ui.conversation

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.VoiceNoteSessionOwner
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.MicHoldButton
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Invariant gate for voice-note microphone permission recovery (#5597): exercises the mounted
 * production recorder permission binding across prompt dismissal/cancellation, repeated denials,
 * permanent denial / Settings recovery, overlapping taps, launch failures, stale-owner drops, and
 * single-tap consumption in [MicHoldButton].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceMicPermissionLifecycleCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val folder = TemporaryFolder()

    /**
     * Drives the actual production `rememberVoicePermissionRequest` + `rememberVoiceRecorderBinding`
     * without remounting: raw cancellation (`RESULT_CANCELED`), explicit denial, retry in the same
     * composer, and immediate recording once granted in Settings.
     */
    @Test
    fun mountedProductionRecorderRecoversAcrossCancellationDenialAndSettingsGrant() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val registry = MicPermissionRegistry()
        val scope = TestScope()
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val key = VoiceNoteKey("account", "ab".repeat(32))
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore(NoOpDrafts),
                accounts = emptyList(),
                activeAccountRef = "account",
                accountIdHexResolver = { null },
            )
        val owner = createSessionOwner(app, scope, dispatcher)
        lateinit var recorder: VoiceRecordingController
        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                val requestPermission = rememberVoicePermissionRequest(appState, app) { true }
                val bound = rememberVoiceRecorderBinding(owner, key) { requestPermission() }
                SideEffect { recorder = bound }
            }
        }
        composeRule.waitForIdle()
        scope.testScheduler.runCurrent()

        // 1. First tap launches prompt; user dismisses via Back/outside tap (raw RESULT_CANCELED).
        composeRule.runOnIdle { assertFalse(recorder.start()) }
        assertEquals(1, registry.launchCount)
        composeRule.runOnIdle { registry.dispatchRaw(Activity.RESULT_CANCELED, null) }
        composeRule.runOnIdle { assertNotNull("cancellation must show recoverable notice", appState.toast) }

        // 2. Second tap in the SAME mounted composer must launch again (not latched off).
        composeRule.runOnIdle { assertFalse(recorder.start()) }
        assertEquals(2, registry.launchCount)
        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }

        // 3. Third tap still retries via Android rather than silently failing.
        composeRule.runOnIdle { assertFalse(recorder.start()) }
        assertEquals(3, registry.launchCount)
        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }

        // 4. User grants RECORD_AUDIO in Settings and returns to the same mounted composer.
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        composeRule.runOnIdle {
            assertTrue("recorder must start immediately after Settings grant", recorder.start())
            assertEquals("no redundant prompt once granted", 3, registry.launchCount)
            recorder.release()
        }
    }

    /**
     * Realistic rationale progression (`false` on fresh install -> cancelled -> `true` on first
     * explicit denial -> `false` on permanent denial) distinguishes retryable vs Settings notices
     * while keeping Android as the source of truth if the user switches Settings to "Ask every time".
     */
    @Test
    fun rationaleTransitionsDistinguishCancellationDenialAndPermanentDenialWithoutLockout() {
        val registry = MicPermissionRegistry()
        var granted = false
        var canShowRationale = false
        var retryableNotices = 0
        var settingsNotices = 0
        lateinit var requestPermission: () -> Boolean

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                requestPermission =
                    rememberVoiceMicPermissionGate(
                        hasPermission = { granted },
                        canShowRationale = { canShowRationale },
                        onDeniedRetryable = { retryableNotices += 1 },
                        onDeniedOpenSettings = { settingsNotices += 1 },
                    )
            }
        }

        // Fresh install (canShowRationale == false): interrupted/cancelled dialog stays retryable.
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(1, registry.launchCount)
        composeRule.runOnIdle { registry.dispatchRaw(Activity.RESULT_CANCELED, null) }
        composeRule.runOnIdle {
            assertEquals(1, retryableNotices)
            assertEquals(0, settingsNotices)
        }

        // Second attempt explicitly denied: Android flips shouldShowRequestPermissionRationale to true.
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(2, registry.launchCount)
        canShowRationale = true
        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }
        composeRule.runOnIdle {
            assertEquals(2, retryableNotices)
            assertEquals(0, settingsNotices)
        }

        // Third attempt permanently denied ("Don't ask again"): rationale returns to false -> Settings notice.
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(3, registry.launchCount)
        canShowRationale = false
        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }
        composeRule.runOnIdle {
            assertEquals(2, retryableNotices)
            assertEquals(1, settingsNotices)
        }

        // User changes Settings to "Ask every time": next tap still queries Android and can grant.
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(4, registry.launchCount)
        granted = true
        composeRule.runOnIdle { registry.dispatchDecision(granted = true) }
        composeRule.runOnIdle {
            assertEquals(2, retryableNotices)
            assertEquals(1, settingsNotices)
            assertTrue(requestPermission())
            assertEquals(4, registry.launchCount)
        }
    }

    /** Overlapping taps while a dialog is open launch once; ActivityNotFoundException clears in-flight state. */
    @Test
    fun overlappingTapsDeduplicateAndLaunchFailureRecovers() {
        val registry = MicPermissionRegistry()
        var retryableNotices = 0
        var settingsNotices = 0
        lateinit var requestPermission: () -> Boolean

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                requestPermission =
                    rememberVoiceMicPermissionGate(
                        hasPermission = { false },
                        canShowRationale = { true },
                        onDeniedRetryable = { retryableNotices += 1 },
                        onDeniedOpenSettings = { settingsNotices += 1 },
                    )
            }
        }

        composeRule.runOnIdle {
            assertFalse(requestPermission())
            assertFalse(requestPermission())
            assertFalse(requestPermission())
        }
        assertEquals("overlapping taps must launch only once", 1, registry.launchCount)

        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }
        composeRule.runOnIdle { assertEquals(1, retryableNotices) }

        registry.failNextLaunches = 1
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        composeRule.runOnIdle {
            assertEquals("ActivityNotFoundException must present Settings guidance", 1, settingsNotices)
        }
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals("in-flight flag must clear after launch failure", 3, registry.launchCount)
    }

    /** A late permission result arriving after the conversation owner changed drops notices and clears in-flight. */
    @Test
    fun latePermissionResultAfterOwnerChangeDropsNoticeAndClearsInFlight() {
        val registry = MicPermissionRegistry()
        var current = true
        var retryableNotices = 0
        var settingsNotices = 0
        lateinit var requestPermission: () -> Boolean

        composeRule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                requestPermission =
                    rememberVoiceMicPermissionGate(
                        hasPermission = { false },
                        canShowRationale = { false },
                        isCurrent = { current },
                        onDeniedRetryable = { retryableNotices += 1 },
                        onDeniedOpenSettings = { settingsNotices += 1 },
                    )
            }
        }

        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(1, registry.launchCount)
        current = false
        composeRule.runOnIdle { registry.dispatchDecision(granted = false) }
        composeRule.runOnIdle {
            assertEquals("stale owner must not emit retryable notice", 0, retryableNotices)
            assertEquals("stale owner must not emit settings notice", 0, settingsNotices)
        }
        // In-flight was still cleared even though the notice was dropped.
        current = true
        composeRule.runOnIdle { assertFalse(requestPermission()) }
        assertEquals(2, registry.launchCount)
    }

    /** Pointer press on [MicHoldButton] when permission is denied consumes down so onClick does not double-fire. */
    @Test
    fun micHoldButtonDoesNotDoubleFirePermissionRequestOnSingleTap() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val scope = TestScope()
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        var startRequests = 0
        val controller =
            VoiceRecordingController(
                context = app,
                outputDirectory = folder.root,
                scope = scope,
                onPermissionRequest = {
                    startRequests += 1
                    false
                },
                onRecordingComplete = { _, _ -> },
                onError = { throw it },
                mainDispatcher = dispatcher,
                recorderDispatcher = dispatcher,
            )

        composeRule.setContent {
            MaterialTheme {
                MicHoldButton(controller = controller)
            }
        }

        composeRule.onNodeWithTag("composer.voice.launcher").performTouchInput {
            down(center)
            up()
        }
        composeRule.runOnIdle {
            assertEquals(
                "single pointer tap without permission must call controller.start() once",
                1,
                startRequests,
            )
        }
    }

    /** Creates an isolated [VoiceNoteSessionOwner] backed by [folder] and the test dispatcher. */
    private fun createSessionOwner(
        app: Application,
        scope: TestScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): VoiceNoteSessionOwner =
        VoiceNoteSessionOwner(
            store = VoiceDraftStore(folder.root),
            newController = { _, hooks ->
                VoiceRecordingController(
                    context = app,
                    outputDirectory = hooks.outputDirectory,
                    scope = scope,
                    onPermissionRequest = hooks.onPermissionRequest,
                    onRecordingComplete = hooks.onRecordingComplete,
                    onError = { throw it },
                    mainDispatcher = dispatcher,
                    recorderDispatcher = dispatcher,
                )
            },
            presentError = { throw it },
            presentElsewhere = { error("unexpected microphone owner") },
            hasMicrophonePermission = { true },
            scope = scope,
            io = dispatcher,
        )

    private object NoOpDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}

private class MicPermissionRegistry :
    ActivityResultRegistry(),
    ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    var requestCode = 0
    var launchCount = 0
    var failNextLaunches = 0

    /** Records the launched request code and optionally throws [ActivityNotFoundException]. */
    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        this.requestCode = requestCode
        launchCount += 1
        if (failNextLaunches > 0) {
            failNextLaunches -= 1
            throw ActivityNotFoundException("No Activity found to handle $contract")
        }
    }

    /** Delivers a raw activity result (such as [Activity.RESULT_CANCELED] on dialog dismissal). */
    fun dispatchRaw(
        resultCode: Int,
        data: Intent?,
    ) {
        dispatchResult(requestCode, resultCode, data)
    }

    /** Delivers an explicit `RECORD_AUDIO` grant or denial through the platform intent extras. */
    fun dispatchDecision(granted: Boolean) {
        val data =
            Intent().apply {
                putExtra(
                    ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSIONS,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                )
                putExtra(
                    ActivityResultContracts.RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS,
                    intArrayOf(
                        if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED,
                    ),
                )
            }
        dispatchResult(requestCode, Activity.RESULT_OK, data)
    }
}
