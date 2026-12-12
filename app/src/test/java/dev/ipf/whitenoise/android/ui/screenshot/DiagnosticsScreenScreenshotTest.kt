package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.core.DiagnosticIdentityPresentation
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnosticStatus
import dev.ipf.whitenoise.android.ui.settings.DIAGNOSTICS_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.DiagnosticLogEntry
import dev.ipf.whitenoise.android.ui.settings.DiagnosticsContent
import dev.ipf.whitenoise.android.ui.settings.diagnosticsState
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class DiagnosticsScreenScreenshotTest : ShotsComposeTest() {
    /** Pins the empty Events card and truthful Idle indicator in dark mode. */
    @Test fun diagnosticsScreenDefaultDark() {
        renderDiagnostics(
            performanceStatus =
                PerformanceDiagnosticStatus(
                    available = true,
                    active = false,
                    remainingMillis = 0L,
                    emittedCount = 0,
                    droppedCount = 0,
                ),
        )
        composeRule
            .onNodeWithTag(DIAGNOSTICS_CONTENT_TAG)
            .captureRoboImage("src/test/snapshots/diagnostics_screen_default_dark.png")
    }

    /** Pins the active performance session status without introducing live timers. */
    @Test fun diagnosticsScreenPerformanceActiveDark() {
        renderDiagnostics(
            performanceStatus =
                PerformanceDiagnosticStatus(
                    available = true,
                    active = true,
                    remainingMillis = 29L * 60L * 1_000L,
                    emittedCount = 2,
                    droppedCount = 0,
                ),
        )
        composeRule.onNodeWithTag("diagnostics.actions").performClick()
        composeRule.onNodeWithTag("diagnostics.action.health").performClick()
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithTag("diagnostics.health").assertIsDisplayed()
        composeRule.onNodeWithTag("diagnostics.actions.menu").assertDoesNotExist()
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/diagnostics_screen_performance_active_dark.png")

        val exportNotice = "Included in the next Stored diagnostic logs export"
        composeRule
            .onNodeWithTag("diagnostics.health")
            .performScrollToNode(hasText(exportNotice, substring = true))
        composeRule.onNodeWithText(exportNotice, substring = true).assertIsDisplayed()
    }

    /** Renders the SDK event through the formatter while suppressing wall-clock-dependent relative time. */
    @Test fun diagnosticsScreenSupersededGroupChangeDark() {
        renderDiagnostics(
            entries = listOf(supersededGroupChangeEntry()),
            streaming = true,
            performanceStatus =
                PerformanceDiagnosticStatus(
                    available = false,
                    active = false,
                    remainingMillis = 0L,
                    emittedCount = 0,
                    droppedCount = 0,
                ),
        )
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("[alice] group event"))
        composeRule.onNodeWithText("[alice] group event").assertIsDisplayed()
        listOf("private-account", "private-group", "private-commit", "private-payload").forEach {
            composeRule.onNodeWithText(it, substring = true).assertDoesNotExist()
        }
        composeRule
            .onNodeWithTag(DIAGNOSTICS_CONTENT_TAG)
            .captureRoboImage("src/test/snapshots/diagnostics_screen_superseded_group_change_dark.png")
    }

    private fun renderDiagnostics(
        performanceStatus: PerformanceDiagnosticStatus,
        entries: List<DiagnosticLogEntry> = emptyList(),
        streaming: Boolean = false,
    ) {
        composeRule.setThemedSurface(ShotsLook.Dark, modifier = Modifier.fillMaxSize()) {
            DiagnosticsContent(
                state =
                    diagnosticsState(
                        relayHealth = null,
                        activeAccountRef = null,
                        accountCount = 0,
                        bootstrapRelayCount = 0,
                        eventCount = entries.size,
                        streaming = streaming,
                        sendingPing = false,
                        performanceStatus = performanceStatus,
                    ),
                entries = entries,
                onBack = {},
                onRefresh = {},
                onSendToSelf = {},
                onClear = {},
                onPerformanceEnabledChange = {},
            )
        }
    }

    /** Supplies a stable identity and hides relative time while exercising the real SDK formatter. */
    private fun supersededGroupChangeEntry(): DiagnosticLogEntry {
        val event =
            MarmotEventFfi.GroupChangeSuperseded(
                accountIdHex = "private-account",
                accountLabel = "alice",
                groupIdHex = "private-group",
                commitIdHex = "private-commit",
                kind = "group_profile",
                outcome = "conflict",
                reason = "private-payload",
            )
        return DiagnosticLogEntry(
            id = "superseded-group-change",
            timestamp = 0uL,
            text =
                DiagnosticFormatter.describe(
                    event,
                    DiagnosticIdentityPresentation(
                        accountLabel = { label, _ -> label },
                        publicIdentity = IdentityFormatter::short,
                    ),
                ),
        )
    }
}
