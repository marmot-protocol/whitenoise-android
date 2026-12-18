package dev.ipf.whitenoise.android.ui.qr

import android.Manifest
import android.app.Application
import androidx.activity.ComponentDialog
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SensitiveQrKind
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Exercise the actual full-screen scanner's permission registry, lifecycle resumption and callback ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QrScannerRouteTest {
    @get:Rule val composeRule = createComposeRule()
    private val visible = mutableStateOf(true)
    private val registry = PermissionRegistry()
    private lateinit var lifecycle: ScreenLifecycle
    private var mounts = 0
    private var disposals = 0
    private var scans = 0
    private var scan: ((String) -> Unit)? = null
    private var fail: ((String) -> Unit)? = null

    /** A denied Android result never starts camera work; a subsequent actual grant does. */
    @Test fun permissionRegistryControlsCameraMount() {
        show(granted = false)
        composeRule.onNodeWithTag("qr_scanner.permission_pending").assertExists()
        composeRule.runOnIdle {
            assertEquals(1, registry.launches)
            registry.deliver(false)
        }
        composeRule.onNodeWithTag("qr_scanner.recovery").assertExists()
        composeRule.runOnIdle { assertEquals(0, mounts) }
        composeRule.runOnIdle {
            permission(true)
            lifecycle.resumeAgain()
        }
        composeRule.onNodeWithTag("real_camera_boundary").assertExists()
        composeRule.runOnIdle { assertEquals(1, mounts) }
    }

    /** A failed settings intent leaves the permission card available for another attempt. */
    @Test fun settingsLaunchFailureKeepsPermissionRecoveryAvailable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        show(granted = false)
        composeRule.onNodeWithTag("qr_scanner.permission_pending").assertExists()
        composeRule.runOnIdle {
            shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(Manifest.permission.CAMERA, false)
            registry.deliver(false)
        }
        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            composeRule.onNodeWithText(app.getString(R.string.open_settings)).performClick()
            composeRule.onNodeWithText(app.getString(R.string.android_settings_open_failed)).assertExists()
            composeRule.onNodeWithTag("qr_scanner.recovery").assertHasClickAction()
            composeRule.onNodeWithTag("qr_scanner.error_dialog").assertDoesNotExist()
            composeRule.runOnIdle { assertEquals(0, mounts) }
        } finally {
            android.checkActivities(false)
        }
    }

    /** Revoking permission in Android settings removes the camera when this scanner resumes. */
    @Test fun permissionRevocationOnResumeDisposesCamera() {
        show(granted = true)
        composeRule.onNodeWithTag("real_camera_boundary").assertExists()
        composeRule.runOnIdle {
            permission(false)
            lifecycle.resumeAgain()
        }
        composeRule.onNodeWithTag("real_camera_boundary").assertDoesNotExist()
        composeRule.onNodeWithTag("qr_scanner.recovery").assertExists()
        composeRule.runOnIdle {
            assertEquals(1, disposals)
            assertEquals(0, registry.launches)
        }
    }

    /** Native failure tears down the failed camera; Retry starts one fresh binding. */
    @Test fun cameraFailureHasRealRetryAndNoPretendTarget() {
        show(granted = true)
        composeRule.runOnIdle { requireNotNull(fail)("Camera is unavailable.") }
        composeRule.onNodeWithTag("qr_scanner.target").assertDoesNotExist()
        composeRule.onNodeWithTag("qr_scanner.retry").performClick()
        composeRule.onNodeWithTag("real_camera_boundary").assertExists()
        composeRule.runOnIdle {
            assertEquals(2, mounts)
            assertEquals(1, disposals)
        }
    }

    /** The error dialog's Close action cancels the scanner without remounting or delivering a result. */
    @Test fun cameraErrorCloseDismissesWithoutRetry() {
        show(granted = true)
        composeRule.runOnIdle { requireNotNull(fail)("Camera is unavailable.") }
        composeRule.onNodeWithTag("qr_scanner.error_close").performClick()
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, mounts)
            assertEquals(1, disposals)
            assertEquals(0, scans)
        }
    }

    /** Android Back reaches the error dialog's real dismissal callback and closes the scanner. */
    @Test fun cameraErrorBackDismissesWithoutRetry() {
        show(granted = true)
        composeRule.runOnIdle { requireNotNull(fail)("Camera is unavailable.") }
        composeRule.onNodeWithTag("qr_scanner.error_dialog").assertExists()
        composeRule.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, mounts)
            assertEquals(1, disposals)
            assertEquals(0, scans)
        }
    }

    /** A result after composition disposal cannot reach the production caller. */
    @Test fun disposedScannerRejectsLateScanCallback() {
        show(granted = true)
        composeRule.runOnIdle { visible.value = false }
        composeRule.runOnIdle {
            requireNotNull(scan)("late test payload")
            assertEquals(0, scans)
        }
    }

    /** Android Back on the full-screen scanner returns to its opener, disposing the camera and delivering nothing. */
    @Test fun systemBackClosesTheFullScreenScannerWithoutResult() {
        show(granted = true)
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).assertExists()
        composeRule.onNodeWithContentDescription("Drag handle").assertDoesNotExist()
        composeRule.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(false, visible.value)
            assertEquals(1, disposals)
            assertEquals(0, scans)
        }
    }

    /** Close uses the caller's dismissal and disposes the scanner without delivering a scan. */
    @Test fun closeDisposesCameraWithoutResult() {
        show(granted = true)
        composeRule.onNodeWithTag("qr_scanner.close").performClick()
        composeRule.runOnIdle {
            assertEquals(1, disposals)
            assertEquals(0, scans)
        }
    }

    @Test fun acceptedScanRetiresCameraBeforeDeliveringExactlyOnceAfterHide() {
        show(granted = true)
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnIdle {
            requireNotNull(scan)("accepted synthetic payload")
            requireNotNull(scan)("duplicate synthetic payload")
            assertEquals(0, scans)
            // Production delivers from a main-looper task, whose frame applies the write; the paused test clock
            // has no such task, so apply it here as the looper would.
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.runOnIdle {
            assertEquals(1, disposals)
            assertEquals(0, scans)
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle { assertEquals(1, scans) }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle { assertEquals(1, scans) }
    }

    /** Close retires camera ingress before the exit motion, and the caller hears of it only when the exit ends. */
    @Test fun closingRejectsLateCameraIngressBeforeTheExitCompletes() {
        show(granted = true)
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("qr_scanner.close").performClick()
        composeRule.runOnIdle {
            requireNotNull(scan)("late synthetic payload")
            assertEquals(0, scans)
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.runOnIdle {
            assertEquals(1, disposals)
            assertTrue(visible.value)
        }
        composeRule.mainClock.advanceTimeBy(800)
        composeRule.runOnIdle {
            assertEquals(0, scans)
            assertEquals(false, visible.value)
        }
    }

    /** Default contact mode blocks sensitive QRs with a warning; Scan again remounts and Close exits cleanly. */
    @Test fun sensitiveQrBlocksWithWarningAndAllowsScanAgainOrClose() {
        show(granted = true)
        composeRule.runOnIdle { requireNotNull(scan)("nsec1" + "q".repeat(58)) }
        composeRule.onNodeWithTag(QR_SENSITIVE_WARNING_TAG).assertExists()
        composeRule.onNodeWithTag("real_camera_boundary").assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(0, scans)
            assertEquals(1, disposals)
        }
        composeRule.onNodeWithTag(QR_SENSITIVE_SCAN_AGAIN_TAG).performClick()
        composeRule.onNodeWithTag(QR_SENSITIVE_WARNING_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("real_camera_boundary").assertExists()
        composeRule.runOnIdle { assertEquals(2, mounts) }

        composeRule.runOnIdle { requireNotNull(scan)("bunker://pubkey?relay=wss://relay.example") }
        composeRule.onNodeWithTag(QR_SENSITIVE_WARNING_TAG).assertExists()
        composeRule.onNodeWithTag(QR_SENSITIVE_CLOSE_TAG).performClick()
        composeRule.onNodeWithTag(QR_SCANNER_CONTENT_TAG).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(0, scans)
            assertEquals(false, visible.value)
        }
    }

    /** Credential scanners that explicitly opt in to a sensitive kind still receive it without a false warning. */
    @Test fun explicitlyAllowedSensitivePayloadStillDelivers() {
        show(granted = true, allowedSensitivePayloads = setOf(SensitiveQrKind.PrivateKey))
        composeRule.runOnIdle { requireNotNull(scan)("nsec1" + "q".repeat(58)) }
        composeRule.onNodeWithTag(QR_SENSITIVE_WARNING_TAG).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, scans) }
    }

    /** The camera slot replaces hardware only; all scanner permission/state/disposal code runs unchanged. */
    private fun show(
        granted: Boolean,
        allowedSensitivePayloads: Set<SensitiveQrKind> = emptySet(),
    ) {
        permission(granted)
        lifecycle = composeRule.runOnUiThread { ScreenLifecycle().apply { resumeAgain() } }
        composeRule.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides registry,
                LocalLifecycleOwner provides lifecycle,
            ) {
                WhiteNoiseTheme {
                    if (visible.value) {
                        QrScannerDialog(
                            onDismiss = { visible.value = false },
                            onScan = {
                                scans++
                                visible.value = false
                            },
                            allowedSensitivePayloads = allowedSensitivePayloads,
                            cameraContent = { onScan, onError, _ ->
                                DisposableEffect(Unit) {
                                    mounts++
                                    scan = onScan
                                    fail = onError
                                    onDispose { disposals++ }
                                }
                                Box(Modifier.fillMaxSize().testTag("real_camera_boundary"))
                            },
                        )
                    }
                }
            }
        }
    }

    /** Change the actual permission queried by ContextCompat, without assigning presentation state. */
    private fun permission(granted: Boolean) {
        val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())
        if (granted) {
            app.grantPermissions(Manifest.permission.CAMERA)
        } else {
            app.denyPermissions(Manifest.permission.CAMERA)
        }
    }

    private class ScreenLifecycle : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        /** Return from settings through the same resume event observed by the real screen. */
        fun resumeAgain() {
            registry.currentState = Lifecycle.State.STARTED
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    private class PermissionRegistry :
        ActivityResultRegistry(),
        ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        var launches = 0
        private var request: Int? = null

        /** Record the real contract launch without opening any external permission UI. */
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            request = requestCode
            launches++
        }

        /** Dispatch through the registered ActivityResult callback. */
        fun deliver(granted: Boolean) {
            assertTrue(dispatchResult(requireNotNull(request), granted))
        }
    }
}
