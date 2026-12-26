package dev.ipf.whitenoise.android.ui.profile

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Removing a person from a group on the Groups page of their profile while no relay has confirmed it. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class PersonGroupsUnconfirmedRemovalTest {
    @get:Rule val rule = createComposeRule()

    /**
     * This page is outside the group's chat, which is the only place that shows the chat's own notice. The page says
     * by itself that the change is still being sent, and the parent profile reads its groups again.
     */
    @Test
    fun anUnconfirmedRemovalIsStillBeingSentOnThisPageToo() {
        val fixture = MembershipAuthorityFixture()
        fixture.removalDisposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
        var groups by mutableStateOf(listOf(fixture.fast, fixture.slow))
        var mounted by mutableStateOf(true)
        val feedback = mutableListOf<ToastMessage?>()
        try {
            rule.setUiOtherContent {
                if (mounted) {
                    PersonGroupsMembershipContent(
                        appState = fixture.state,
                        account = fixture.account,
                        personHex = fixture.person,
                        personName = "River",
                        groups = groups,
                        ownerIsCurrent = { true },
                        onFeedback = feedback::add,
                        onMembershipChanged = { groups = groups - fixture.fast },
                        rows = groups.map { PersonSharedGroupRow(it.id, it.group.name.orEmpty()) },
                        unresolved = false,
                        onBack = {},
                        onOpen = {},
                        onAdd = {},
                        onRetry = {},
                        avatar = { null },
                    )
                }
            }
            val menu = "groups_in_common.menu.${fixture.fast.id}"
            await { rule.onAllNodesWithTag(menu).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(menu).performClick()
            rule.onNodeWithText("Remove River from Fast group").performClick()
            rule.onNodeWithTag("confirmation.confirm").performClick()
            await { feedback.isNotEmpty() }
            rule.onNodeWithTag("groups_in_common.group.${fixture.fast.id}").assertDoesNotExist()
            rule.onNodeWithTag("groups_in_common.group.${fixture.slow.id}").assertIsDisplayed()
            rule.runOnIdle {
                assertEquals("nothing is sent again", 1, fixture.commits.size)
                assertEquals("neither done nor failed", listOf<ToastMessage?>(null), feedback.toList())
                assertNull(fixture.state.toast)
                val notice = checkNotNull(fixture.state.transientNotice)
                assertEquals(AppText.Resource(R.string.group_pending_commit_sending_title), notice.title)
                assertEquals(AppText.Resource(R.string.group_pending_commit_sending_body), notice.detail)
                assertEquals(TransientNoticeKind.Information, notice.kind)
                assertNull("the chat's own notice stays unseen here", notice.conversation)
            }
        } finally {
            fixture.close()
            rule.runOnIdle { mounted = false }
            rule.waitForIdle()
        }
    }

    /** Native work resumes on Android's main looper, outside the Compose clock. */
    private fun await(condition: () -> Boolean) =
        rule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
            condition()
        }
}
