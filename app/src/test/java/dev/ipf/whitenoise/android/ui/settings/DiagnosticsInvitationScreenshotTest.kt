package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DiagnosticsInvitation
import dev.ipf.whitenoise.android.state.diagnosticsInvitation
import dev.ipf.whitenoise.android.ui.chats.DIAGNOSTICS_INVITATION_DECLINE_TAG
import dev.ipf.whitenoise.android.ui.chats.DIAGNOSTICS_INVITATION_REVIEW_TAG
import dev.ipf.whitenoise.android.ui.chats.DiagnosticsInvitationBanner
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The deferred diagnostics question: its chat-list card and the sheet it opens for a new install. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DiagnosticsInvitationScreenshotTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test fun cardLight() = captureCard("light", dark = false)

    @Test fun cardDark() = captureCard("dark", dark = true)

    @Test fun cardAfterRecordingEnded() = captureCard("later", dark = false, logsKept = false)

    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    fun cardLargeRtl() = captureCard("large_rtl", dark = true, fontScale = 1.6f, rtl = true)

    @Test fun sheetLight() = captureSheet("light", dark = false)

    @Test fun sheetDark() = captureSheet("dark", dark = true)

    @Test
    @Config(qualifiers = "ar-w360dp-h780dp-mdpi")
    fun sheetLargeRtl() = captureSheet("large_rtl", dark = true, fontScale = 1.3f)

    /** A new install is never asked at startup; Review opens the sheet and closing it declines and deletes. */
    @Test
    fun startupWaitsForTheCardAndClosingDeclinesBoth() {
        val state = invitedState()
        val owner = StartupDiagnosticsCloseState()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { StartupUsageDiagnosticsPrompt(state, owner) }
        }
        composeRule.waitForIdle()
        assertEquals(StartupDiagnosticsPromptState.CLOSED, owner.prompt)
        state.diagnosticsInvitation.openRequested = true
        composeRule.waitForIdle()
        assertEquals(StartupDiagnosticsPromptState.CHOICE, owner.prompt)
        composeRule.onNodeWithText(context.getString(R.string.diagnostics_unshared_logs_note)).assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            owner.prompt == StartupDiagnosticsPromptState.CLOSED && !owner.busy &&
                !state.diagnosticsInvitation.openRequested
        }
        assertFalse(state.diagnosticsInvitation.pending)
        assertFalse(state.diagnosticsInvitation.purgePending)
        assertEquals(UsageDiagnosticsDecisionFfi.DECLINED, state.usageDiagnosticsSettings?.decision)
        assertFalse(state.auditLogSettings?.enabled ?: true)
    }

    private fun invitedState() =
        privacyAppState(
            UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED,
            preferencesName = "diagnostics-invitation-screenshot",
            seedPreferences = { putLong(DiagnosticsInvitation.STARTED_KEY, System.currentTimeMillis()) },
        ).also { runBlocking { it.refreshSecurityPrivacySettings() } }

    private fun captureCard(
        name: String,
        dark: Boolean,
        fontScale: Float = 1f,
        rtl: Boolean = false,
        logsKept: Boolean = true,
    ) {
        var reviews = 0
        var declines = 0
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                            DiagnosticsInvitationBanner(
                                onReview = { reviews++ },
                                onDecline = { declines++ },
                                logsKept = logsKept,
                            )
                        }
                    }
                }
            }
        }
        val body = if (logsKept) R.string.diagnostics_invitation_body else R.string.diagnostics_invitation_body_later
        composeRule.onNodeWithText(context.getString(body)).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_invitation_card_$name.png")
        composeRule.onNodeWithTag(DIAGNOSTICS_INVITATION_DECLINE_TAG).performClick()
        composeRule.onNodeWithTag(DIAGNOSTICS_INVITATION_REVIEW_TAG).performClick()
        assertEquals(1, declines)
        assertEquals(1, reviews)
    }

    private fun captureSheet(
        name: String,
        dark: Boolean,
        fontScale: Float = 1f,
    ) {
        val state = invitedState()
        assertTrue(state.diagnosticsInvitation.recording)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                UsageDiagnosticsPrompt(state, onCloseStarted = {}, onDone = {})
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.diagnostics_prompt_intro)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.diagnostics_unshared_logs_note)).assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/diagnostics_invitation_sheet_$name.png")
    }
}
