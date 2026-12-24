package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the Members page reads from its sort and filter state in each composition. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupMemberListViewStateTest {
    @get:Rule val rule = createComposeRule()

    /**
     * When the page stops offering linked-device choices, the very first composition already lists every status. The
     * other choices stay, and the hidden choice does not return when the page offers it again.
     */
    @Test
    fun aHiddenDeviceChoiceIsGoneInTheFirstComposition() {
        val group = conversationTimelineTestGroup()
        val controller =
            ConversationController(
                appState =
                    conversationTimelineTestAppState(
                        ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
                    ),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            )
        val canSeePeerStatus = mutableStateOf(true)
        val composed = mutableListOf<Pair<Boolean, GroupMemberListView>>()
        lateinit var viewState: MutableState<GroupMemberListView>
        try {
            rule.setContent {
                val offered = canSeePeerStatus.value
                viewState =
                    rememberGroupMemberListViewState(controller, membersExpanded = true, canSeePeerStatus = offered)
                composed += offered to viewState.value
            }
            val admins = GroupMemberListView(role = GroupMemberRoleFilter.Admins)
            val adminsToUpdate = admins.copy(devices = GroupMemberDeviceFilter.NeedsUpdate)
            rule.runOnIdle { viewState.value = adminsToUpdate }
            rule.runOnIdle {
                assertEquals(true to adminsToUpdate, composed.last())
                composed.clear()
                canSeePeerStatus.value = false
            }
            rule.runOnIdle {
                assertEquals("first composition after the choice is hidden", false to admins, composed.first())
                composed.clear()
                canSeePeerStatus.value = true
            }
            rule.runOnIdle { assertEquals(true to admins, composed.last()) }
        } finally {
            controller.onCleared()
        }
    }
}
