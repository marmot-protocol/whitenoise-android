package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import android.os.Looper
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
import dev.ipf.whitenoise.android.state.GroupInvitePlanTestFixture
import dev.ipf.whitenoise.android.state.inviteMembers
import dev.ipf.whitenoise.android.state.refreshManagementState
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.RootToastSnackbarEffect
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Screen readers hear a pending member and a failed invite without moving focus to them. */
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

    /** The ring only decorates a row that already says it is pending, so it is no extra stop for a screen reader. */
    @Test fun thePendingRingIsNotAStopOfItsOwn() {
        show {
            PendingGroupInviteRow(NAME, PENDING, "ada", null, onClick = {})
            PendingGroupInviteRow(NAME, null, "ada", null, onClick = null, status = { Text(PENDING) })
        }
        composeRule.onAllNodesWithText(NAME).assertCountEquals(2)
        composeRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    /** An invite MDK rejects takes back its pending member and reaches the Members page's polite banner region. */
    @Test fun aFailedInviteIsAnnouncedOnTheMembersPage() {
        val release = CompletableDeferred<Unit>()
        val fixture =
            GroupInvitePlanTestFixture(
                loseReply = true,
                selectedOverride = { emptyList() },
                beforeInvite = { _, _, _ -> release.await() },
            )
        val controller = fixture.controller
        val snackbars = SnackbarHostState()
        val title = ApplicationProvider.getApplicationContext<Context>().getString(FAILURE)
        composeRule.setContent {
            WhiteNoiseTheme {
                RootToastSnackbarEffect(fixture.state, snackbars, retryLabel = "Retry", onScreen = SHOWN)
                CompositionLocalProvider(LocalTopNoticeHost provides TopNoticeHost(snackbars, notice = { null })) {
                    SettingsScaffold(title = "Members", onBack = {}) {}
                }
            }
        }
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        try {
            var accepted: Boolean? = null
            scope.launch {
                controller.refreshManagementState()
                accepted = controller.inviteMembers(listOf(PEER))
            }
            awaitController { controller.pendingInviteMemberRefs == listOf(PEER) }
            composeRule.onAllNodesWithText(title, substring = true).assertCountEquals(0)
            release.complete(Unit)
            awaitController { accepted != null }
            assertEquals(false, accepted)
            assertTrue(controller.pendingInviteMemberRefs.isEmpty())
            composeRule
                .onNode(
                    hasText(title, substring = true) and (politeLiveRegion or hasAnyAncestor(politeLiveRegion)),
                    useUnmergedTree = true,
                ).assertExists()
        } finally {
            release.complete(Unit)
            scope.cancel()
            controller.onCleared()
        }
    }

    /** Runs the paused main looper until the invite's background work reaches [condition]. */
    private fun awaitController(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }

    /** Hosts one row in the app theme. */
    private fun show(row: @Composable () -> Unit) {
        composeRule.setContent { WhiteNoiseTheme { Column { row() } } }
    }

    private companion object {
        const val NAME = "Ada Lovelace"
        const val PENDING = "Invite pending"
        val SHOWN = MutableStateFlow(true)
        val PEER = "cc".repeat(32)
        val FAILURE = R.string.toast_couldnt_add_members
        val politeLiveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    }
}
