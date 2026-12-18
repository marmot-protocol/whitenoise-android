package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertAll
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.whitenoise.android.state.QuarantineRecoveryOutcome
import dev.ipf.whitenoise.android.state.QuarantinedGroupRow
import dev.ipf.whitenoise.android.state.QuarantinedGroupsUiState
import dev.ipf.whitenoise.android.ui.settings.QuarantinedGroupsContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class QuarantinedGroupsScreenshotTest : ShotsComposeTest() {
    @Test fun loadedLight() = capture("quarantine_loaded_light", inventory())

    /** A recovery in progress disables every Retry. */
    @Test fun recoveringDisablesRetry() {
        capture(null, inventory().copy(recoveringGroup = GROUP))
        composeRule.onAllNodesWithTag("quarantine.recover").assertAll(isNotEnabled())
    }

    @Test fun loadedEmpty() = capture("quarantine_empty_light", QuarantinedGroupsUiState(loaded = true))

    @Test fun recoveryAndReloadFailure() =
        capture(
            "quarantine_recovered_reload_error",
            QuarantinedGroupsUiState(
                loaded = true,
                loadFailed = true,
                outcome = QuarantineRecoveryOutcome.Recovered,
            ),
        )

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h780dp-mdpi")
    fun largeRtl() = capture("quarantine_rtl_large", inventory(), rtl = true)

    /** A failed rewind restore shows force-stop guidance in place of Retry. */
    @Test fun rewindRestoreLight() = capture("quarantine_rewind_restore_light", rewindRestore())

    /** A group with unsupported encryption uses the read-only row and its own guidance. */
    @Test fun unsupportedEncryptionLight() = capture("quarantine_unsupported_encryption_light", unsupportedEncryption())

    /** The unsupported encryption guidance wraps on the read-only row in large-text RTL. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h780dp-mdpi")
    fun unsupportedEncryptionDarkLargeRtl() =
        capture(
            "quarantine_unsupported_encryption_dark_large_rtl",
            unsupportedEncryption(),
            dark = true,
            rtl = true,
            scrollTo = "quarantine.reopen",
        )

    /** One group whose stored encryption is unavailable in this version. */
    private fun unsupportedEncryption() =
        QuarantinedGroupsUiState(
            loaded = true,
            rows = listOf(QuarantinedGroupRow(GROUP, AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE)),
        )

    /** One group quarantined for a failed rewind restore, which offers no Retry. */
    private fun rewindRestore() =
        QuarantinedGroupsUiState(
            loaded = true,
            rows = listOf(QuarantinedGroupRow(GROUP, AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED)),
        )

    private fun inventory() =
        QuarantinedGroupsUiState(
            loaded = true,
            rows =
                listOf(
                    QuarantinedGroupRow(GROUP, AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED),
                    QuarantinedGroupRow(
                        "b".repeat(64),
                        AppGroupHydrationQuarantineReasonFfi.PENDING_COMMIT_RECOVERY_FAILED,
                    ),
                ),
        )

    private fun capture(
        name: String?,
        state: QuarantinedGroupsUiState,
        rtl: Boolean = false,
        dark: Boolean = false,
        scrollTo: String = "quarantine.recover",
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark) {
                    QuarantinedGroupsContent(state, onBack = {}, onRefresh = {}, onRecover = {})
                }
            }
        }
        if (rtl) {
            composeRule.onNodeWithTag("quarantine.list").performScrollToNode(hasTestTag(scrollTo))
        }
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val GROUP = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
