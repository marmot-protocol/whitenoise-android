package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.GroupPendingCommitNoticeKind
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Both native delivery states stay legible in every feature theme, including 200% RTL text. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupPendingCommitNoticeScreenshotTest : ShotsComposeTest() {
    /** Sending at the normal Group Info width in light mode. */
    @Test fun sendingLight() = capture(GroupPendingCommitNoticeKind.Sending, FeatureShotTheme.LIGHT)

    /** Sending at the normal Group Info width in dark mode. */
    @Test fun sendingDark() = capture(GroupPendingCommitNoticeKind.Sending, FeatureShotTheme.DARK)

    /** Sending preserves the AMOLED outline and contrast. */
    @Test fun sendingAmoled() = capture(GroupPendingCommitNoticeKind.Sending, FeatureShotTheme.AMOLED)

    /** Sending wraps without clipping at 200% text in a right-to-left layout. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun sendingLargeRtl() = capture(GroupPendingCommitNoticeKind.Sending, FeatureShotTheme.LARGE_RTL)

    /** Stuck is visually distinct from the separate mutation failure that may accompany it. */
    @Test fun stuckLight() = capture(GroupPendingCommitNoticeKind.Stuck, FeatureShotTheme.LIGHT, showError = true)

    /** Stuck keeps its explanation readable on the dark surface. */
    @Test fun stuckDark() = capture(GroupPendingCommitNoticeKind.Stuck, FeatureShotTheme.DARK)

    /** Stuck preserves the AMOLED outline and contrast. */
    @Test fun stuckAmoled() = capture(GroupPendingCommitNoticeKind.Stuck, FeatureShotTheme.AMOLED)

    /** Stuck's longer copy remains complete at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h900dp-mdpi")
    fun stuckLargeRtl() = capture(GroupPendingCommitNoticeKind.Stuck, FeatureShotTheme.LARGE_RTL)

    /** Captures the same padded column as Group Info, optionally retaining its independent error banner. */
    private fun capture(
        kind: GroupPendingCommitNoticeKind,
        theme: FeatureShotTheme,
        showError: Boolean = false,
    ) {
        composeRule.setFeatureShotContent(theme.darkTheme, theme.amoled, theme.fontScale, theme.rtl) {
            Column(
                modifier =
                    Modifier
                        .width(if (theme.rtl) 600.dp else 360.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (showError) {
                    GroupMutationErrorBanner(
                        error = ErrorPresentation(AppText.Plain(MUTATION_ERROR), "operation=group_update code=busy"),
                        onDismiss = {},
                    )
                }
                GroupPendingCommitNotice(kind)
            }
        }
        composeRule.onNodeWithTag(GROUP_PENDING_COMMIT_TAG).assertIsDisplayed()
        if (showError) composeRule.onNodeWithText(MUTATION_ERROR, substring = true).assertIsDisplayed()
        val state = if (kind == GroupPendingCommitNoticeKind.Sending) "sending" else "stuck"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_pending_commit_${state}_${theme.slug}.png")
    }

    private companion object {
        const val MUTATION_ERROR = "The previous group change is still pending."
    }
}
