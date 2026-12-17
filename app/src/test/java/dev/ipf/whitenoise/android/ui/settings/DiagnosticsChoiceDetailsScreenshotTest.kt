package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.isUsageDiagnosticsGranted
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import dev.ipf.whitenoise.android.ui.waitUntilIdleLooper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class DiagnosticsChoiceDetailsScreenshotTest : ShotsComposeV2Test() {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun usageDetailsExpandWithoutGrantingConsent() = captureDetails(logs = false, dark = false)

    @Test fun logDetailsExpandWithoutEnablingUploads() = captureDetails(logs = true, dark = true)

    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    fun logDetailsRemainScrollableWithLargeRtlText() = captureDetails(logs = true, dark = true, fontScale = 1.3f)

    /** Exercises the disclosure saver in the restored composition, independently of dialog windows. */
    @Test fun expandedDetailsSurviveRecreationIndependently() {
        var changes = 0
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Column {
                    listOf("usage" to "Share usage", "logs" to "Share diagnostic logs").forEach { (kind, title) ->
                        DiagnosticsChoiceDetails(
                            title = title,
                            tag = "restore.$kind",
                            details = listOf(R.string.usage_diagnostics_disclosure),
                        ) {
                            ConsentSwitchRow(
                                title = title,
                                subtitle = "Summary",
                                checked = false,
                                enabled = true,
                                saving = false,
                                onCheckedChange = { changes += 1 },
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithContentDescription("Share usage, Details").performClick()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithContentDescription("Share usage, Hide details").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share diagnostic logs, Details").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share usage, Hide details").performClick()
        composeRule.onNodeWithContentDescription("Share usage, Details").assertIsDisplayed()
        assertBothSwitchesOff()
        assertEquals(0, changes)
    }

    /** A failed startup close shows Retry beside an enabled close, in the light theme. */
    @Test fun failedStartupCloseLight() = captureCloseFailure(dark = false)

    /** A failed startup close shows Retry beside an enabled close, in the dark theme. */
    @Test fun failedStartupCloseDark() = captureCloseFailure(dark = true)

    /** A failed startup close keeps Retry and the enabled close reachable at large RTL text. */
    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    fun failedStartupCloseLargeRtl() = captureCloseFailure(dark = true, fontScale = 1.3f, suffix = "large_rtl")

    /** Captures the production startup owner after its real decline callback rejects persistence. */
    private fun captureCloseFailure(
        dark: Boolean,
        fontScale: Float = 1f,
        suffix: String = if (dark) "dark" else "light",
    ) {
        val state =
            privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, beforeSave = {
                error("Rejected diagnostics decline")
            })
        val owner = StartupDiagnosticsCloseState()
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = fontScale) {
            StartupUsageDiagnosticsPrompt(state, owner)
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        composeRule.waitUntilIdleLooper { owner.prompt == StartupDiagnosticsPromptState.CLOSE_ERROR }
        composeRule.onNodeWithText(context.getString(R.string.retry)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.usage_diagnostics_error)).assertIsDisplayed()
        // A failed close can be left unsaved (#2820), so the close glyph is enabled rather than a trap.
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).assertIsEnabled()
        assertFalse(state.isUsageDiagnosticsGranted())
        assertNull(state.diagnostics.observations.ticket())
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_close_failure_$suffix.png")
    }

    private fun captureDetails(
        logs: Boolean,
        dark: Boolean,
        fontScale: Float = 1f,
    ) {
        val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
        runBlocking { state.refreshSecurityPrivacySettings() }
        val usageDisclosure = context.getString(R.string.usage_diagnostics_disclosure)
        val logsDisclosure = context.getString(R.string.diagnostics_group_disclosure)
        val tag = if (logs) "diagnostics.logs.details" else "diagnostics.usage.details"
        val text = if (logs) logsDisclosure else usageDisclosure
        composeRule.setFeatureShotContent(darkTheme = dark, fontScale = fontScale) {
            UsageDiagnosticsPrompt(state, onCloseStarted = {}, onDone = {})
        }
        composeRule.onNodeWithText(usageDisclosure).assertDoesNotExist()
        composeRule.onNodeWithText(logsDisclosure).assertDoesNotExist()
        assertStateDescription(tag, R.string.onboarding_details_collapsed)
        composeRule.onNodeWithTag(tag).performClick()
        assertStateDescription(tag, R.string.onboarding_details_expanded)
        composeRule.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(if (logs) usageDisclosure else logsDisclosure).assertDoesNotExist()
        val suffix = if (logs) "logs" else "usage"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_details_${suffix}_$fontScale.png")
        composeRule
            .onNodeWithText(context.getString(R.string.diagnostics_disable_disclosure))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag(tag).performScrollTo().performClick()
        composeRule.onNodeWithText(text).assertDoesNotExist()
        assertBothSwitchesOff()
        assertEquals(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, state.usageDiagnosticsSettings?.decision)
        assertFalse(state.auditLogSettings?.enabled ?: true)
    }

    private fun assertStateDescription(
        tag: String,
        resId: Int,
    ) = composeRule.onNodeWithTag(tag).assert(
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(resId)),
    )

    private fun assertBothSwitchesOff() =
        composeRule.onAllNodes(isToggleable()).also { switches ->
            switches[0].assertIsOff()
            switches[1].assertIsOff()
        }
}
