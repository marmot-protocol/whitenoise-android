package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.annotation.Config

/** The complete shared disclosure and local-only clearing remain reachable in compact windows. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class DiagnosticsCopyScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun storedLogsLight() = captureStored("light")

    @Test fun storedLogsAmoled() = captureStored("amoled", dark = true)

    @Test fun exportConfirmation() = captureStored("export_confirmation", export = true)

    @Test
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    fun translatedExportConfirmation() = captureStored("export_german_large", export = true, fontScale = 1.6f)

    @Test fun clearConfirmation() = captureStored("confirmation", confirmation = true)

    @Test fun clearConfirmationRtlLarge() =
        captureStored(
            "confirmation_rtl_large",
            confirmation = true,
            fontScale = 1.6f,
            rtl = true,
        )

    @Test fun sharedDisclosureEnd() = capturePromptEnd("light")

    @Test fun sharedDisclosureEndRtlLarge() = capturePromptEnd("rtl_large", dark = true, fontScale = 1.6f, rtl = true)

    @Test
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    fun translatedStoredLogs() = captureStored("german_large", fontScale = 1.6f)

    private fun captureStored(
        name: String,
        dark: Boolean = false,
        confirmation: Boolean = false,
        export: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val state = privacyAppState(UsageDiagnosticsDecisionFfi.DECLINED)
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = rtl) {
                DiagnosticsImprovementsScreen(state, onBack = {})
            }
        }
        composeRule
            .onNodeWithTag("settings.list")
            .performScrollToNode(hasText(context.getString(R.string.delete_audit_logs_subtitle)))
        composeRule.onNodeWithText(context.getString(R.string.delete_audit_logs)).assertContentDescriptionEquals(
            listOf(
                context.getString(R.string.delete_audit_logs),
                context.getString(R.string.diagnostics_storage_device),
                context.getString(R.string.delete_audit_logs_subtitle),
            ).joinToString(". "),
        )
        composeRule.onNodeWithText(context.getString(R.string.delete_audit_logs_subtitle)).assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility),
        )
        if (export) {
            composeRule.onNodeWithText(context.getString(R.string.export_audit_logs)).performScrollTo().performClick()
            composeRule.onNodeWithText(context.getString(R.string.export_audit_logs_confirm_body)).assertIsDisplayed()
        }
        if (confirmation) {
            composeRule.onNodeWithText(context.getString(R.string.delete_audit_logs)).performScrollTo().performClick()
            composeRule.onNodeWithText(context.getString(R.string.diagnostics_clear_confirm_action)).assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_stored_$name.png")
        if (confirmation) {
            composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
            composeRule.onNodeWithText(context.getString(R.string.diagnostics_clear_confirm_title)).assertDoesNotExist()
        }
    }

    private fun capturePromptEnd(
        name: String,
        dark: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, fontScale = fontScale, rtl = rtl) {
                UsageDiagnosticsPrompt(state, onCloseStarted = {}, onDone = {})
            }
        }
        // The sheet intro pushes the logs choice below the fold at large text sizes.
        composeRule.onNodeWithTag("diagnostics.logs.details").performScrollTo().performClick()
        composeRule
            .onNodeWithText(context.getString(R.string.diagnostics_disable_disclosure))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_disclosure_end_$name.png")
    }
}
