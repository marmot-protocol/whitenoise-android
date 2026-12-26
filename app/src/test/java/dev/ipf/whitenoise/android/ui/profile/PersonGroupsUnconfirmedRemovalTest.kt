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
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.presentGroupChangeStillSending
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    /** What the page gave the profile to show, one entry for each removal that ended. */
    private val feedback = mutableListOf<ToastMessage?>()

    /** How often the page asked the profile to read its groups again. */
    private var membershipChanges = 0

    /**
     * This page is outside the group's chat, which is the only place that shows the chat's own notice. The page says
     * by itself that the change is still being sent, and the parent profile reads its groups again.
     */
    @Test
    fun anUnconfirmedRemovalIsStillBeingSentOnThisPageToo() =
        removing { fixture ->
            fixture.removalDisposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
            confirmRemoval(fixture)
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
        }

    /**
     * An earlier change to the same group is still being sent and its notice is on screen. MDK then holds this removal
     * back and the admin chooses to wait, so this page did nothing: it repeats no notice and reads no group again.
     */
    @Test
    fun waitingWithARemovalDoesNotRepeatTheNoticeOfAnEarlierChange() =
        removing { fixture ->
            fixture.removalRefusal = MarmotKitException.GroupCatchingUp(fixture.fast.id)
            confirmRemoval(fixture)
            await { fixture.state.groupChangeConfirmations.pending != null }
            val earlier =
                rule.runOnIdle { fixture.state.presentGroupChangeStillSending(fixture.account, fixture.fast.id) }
            rule.runOnIdle { checkNotNull(fixture.state.groupChangeConfirmations.pending).answer(proceed = false) }
            await { feedback.isNotEmpty() }
            rule.onNodeWithTag("groups_in_common.group.${fixture.fast.id}").assertIsDisplayed()
            rule.runOnIdle {
                assertEquals("nothing is sent again", 1, fixture.commits.size)
                assertEquals("waiting is not a failure", listOf<ToastMessage?>(null), feedback.toList())
                assertNull(fixture.state.toast)
                assertSame("the earlier notice is the last one", earlier, fixture.state.transientNotice)
                assertEquals("nothing changed for the profile", 0, membershipChanges)
            }
        }

    /** Shows River's groups in common on the page alone, and runs [body] while it is open. */
    private fun removing(body: (MembershipAuthorityFixture) -> Unit) {
        val fixture = MembershipAuthorityFixture()
        var groups by mutableStateOf(listOf(fixture.fast, fixture.slow))
        var mounted by mutableStateOf(true)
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
                        onMembershipChanged = {
                            membershipChanges += 1
                            groups = groups - fixture.fast
                        },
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
            body(fixture)
        } finally {
            fixture.close()
            rule.runOnIdle { mounted = false }
            rule.waitForIdle()
        }
    }

    /** Removes River from the fast group on the page, up to the confirmed dialog. */
    private fun confirmRemoval(fixture: MembershipAuthorityFixture) {
        val menu = "groups_in_common.menu.${fixture.fast.id}"
        await { rule.onAllNodesWithTag(menu).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(menu).performClick()
        rule.onNodeWithText("Remove River from Fast group").performClick()
        rule.onNodeWithTag("confirmation.confirm").performClick()
    }

    /** Native work resumes on Android's main looper, outside the Compose clock. */
    private fun await(condition: () -> Boolean) =
        rule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
            condition()
        }
}
