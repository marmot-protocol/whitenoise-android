package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.RootToastSnackbarEffect
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Screen readers hear a pending member and a failed member change without moving focus to them. */
@RunWith(RobolectricTestRunner::class)
class GroupRosterAnnouncementTest {
    @get:Rule val composeRule = createComposeRule()

    /** The name and the pending text sit on one polite live node, for a row that opens actions. */
    @Test fun anActionablePendingInviteAnnouncesItsNameAndState() {
        show { PendingGroupInviteRow(NAME, PENDING, "ada", null, onClick = {}) }
        composeRule.onNode(hasText(NAME) and hasText(PENDING) and politeLiveRegion).assertExists()
    }

    /** A passive row for an invite MDK still holds announces its wrapping status with the name. */
    @Test fun aPassivePendingInviteAnnouncesItsNameAndState() {
        show { PendingGroupInviteRow(NAME, null, "ada", null, onClick = null, status = { Text(PENDING) }) }
        composeRule.onNode(hasText(NAME) and hasText(PENDING) and politeLiveRegion).assertExists()
    }

    /** A failed member change reaches the owning page's banner region, which is a polite live region. */
    @Test fun aFailedMemberChangeIsAnnouncedOnTheMembersPage() {
        val state = emptyAppState()
        val snackbars = SnackbarHostState()
        val title = ApplicationProvider.getApplicationContext<Context>().getString(FAILURE)
        composeRule.setContent {
            WhiteNoiseTheme {
                RootToastSnackbarEffect(state, snackbars, retryLabel = "Retry", onScreen = MutableStateFlow(true))
                CompositionLocalProvider(LocalTopNoticeHost provides TopNoticeHost(snackbars, notice = { null })) {
                    SettingsScaffold(title = "Members", onBack = {}) {}
                }
            }
        }
        composeRule.onAllNodesWithText(title, substring = true).assertCountEquals(0)
        composeRule.runOnIdle { state.presentFailure(FAILURE, "GROUP_INVITE", IllegalStateException("offline")) }
        composeRule
            .onNode(
                hasText(title, substring = true) and (politeLiveRegion or hasAnyAncestor(politeLiveRegion)),
                useUnmergedTree = true,
            ).assertExists()
    }

    /** Hosts one row in the app theme. */
    private fun show(row: @Composable () -> Unit) {
        composeRule.setContent { WhiteNoiseTheme { Column { row() } } }
    }

    private companion object {
        const val NAME = "Ada Lovelace"
        const val PENDING = "Invite pending"
        val FAILURE = R.string.toast_couldnt_add_members
        val politeLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }
}
