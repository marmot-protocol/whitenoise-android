package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.KeyPackageDeletionResult
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.presentKeyPackageDeletionResult
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.robolectric.annotation.Config

/** Verifies the new cause-specific deletion recovery copy in the production snackbar. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class KeyPackageDeletionRecoveryScreenshotTest : ShotsComposeV2Test() {
    /** Shows the no-safe-source explanation without a diagnostic Copy action at ordinary size. */
    @Test fun noUsableRelayLight() = capture("light")

    /** Exercises localized DNS recovery in a long-language, narrow, doubled-font RTL snackbar. */
    @Test
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    fun unavailableHostVerificationGermanDarkLargeRtl() =
        capture(
            suffix = "dns_unavailable_german_dark_large_rtl",
            look = ShotsLook.DarkLargeRtl,
            result = KeyPackageDeletionResult.HostVerificationUnavailable,
            detailResource = R.string.error_couldnt_verify_relay_hosts,
        )

    /** Renders the actual AppState result through the same snackbar visuals used by the app shell. */
    private fun capture(
        suffix: String,
        look: ShotsLook = ShotsLook.Light,
        result: KeyPackageDeletionResult = KeyPackageDeletionResult.NoUsableRelay,
        @StringRes detailResource: Int = R.string.error_no_safe_key_package_source_relay,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val toast = presentRecovery(context, result, detailResource)
        val message = listOfNotNull(toast.title.resolve(context), toast.detail?.resolve(context)).joinToString("\n")
        val expectedMessage =
            context.getString(R.string.toast_couldnt_delete_key_package) + "\n" +
                context.getString(detailResource)
        assertEquals(expectedMessage, message)
        composeRule.setScaledSurface(look, modifier = Modifier.width(if (look.rtl) 320.dp else 360.dp)) {
            val hostState = remember { SnackbarHostState() }
            LaunchedEffect(hostState) {
                hostState.showSnackbar(
                    ToastSnackbarVisuals(
                        message = message,
                        copyable = toast.copyable,
                        tier = toast.tier,
                        copyText = toast.diagnosticReport,
                    ),
                )
            }
            Box(Modifier.fillMaxSize()) {
                WhiteNoiseSnackbarHost(
                    hostState = hostState,
                    modifier = Modifier.align(Alignment.TopCenter).testTag(SNACKBAR_TAG),
                )
            }
        }
        composeRule.onNodeWithText(expectedMessage).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.copy)).assertDoesNotExist()
        composeRule
            .onNodeWithTag(SNACKBAR_TAG)
            .captureRoboImage("src/test/snapshots/key_package_deletion_recovery_$suffix.png")
    }

    /** Asserts the cause-specific resource contract before any snackbar fixture constructs display text. */
    private fun presentRecovery(
        context: Context,
        result: KeyPackageDeletionResult,
        @StringRes detailResource: Int,
    ): ToastMessage {
        val appState = ShotsSettingsFixtures.settingsAppState(activeAccountRef = "test-account", context = context)
        assertFalse(
            appState.presentKeyPackageDeletionResult(
                result = result,
                hostVerificationDetail = AppText.Resource(R.string.error_couldnt_verify_relay_hosts),
            ),
        )
        return requireNotNull(appState.toast).also { toast ->
            assertEquals(AppText.Resource(R.string.toast_couldnt_delete_key_package), toast.title)
            assertEquals(AppText.Resource(detailResource), toast.detail)
        }
    }

    private companion object {
        const val SNACKBAR_TAG = "key-package-deletion-recovery"
    }
}
