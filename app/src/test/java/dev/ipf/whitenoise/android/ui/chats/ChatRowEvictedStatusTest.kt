package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemEvicted
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatRowEvictedStatusTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val removedLabel by lazy { context.getString(R.string.chat_row_removed_badge) }
    private val removedDescription by lazy { context.getString(R.string.chat_row_removed_description) }

    @Test fun evictionShowsAQuietStatusLabelWithATalkBackDescription() {
        render(evicted = true)
        composeRule.onNodeWithText(removedLabel).assertExists()
        composeRule.onNodeWithContentDescription(removedDescription).assertExists()
    }

    @Test fun theEvictedStatusExposesOneAccessibilityNode() {
        render(evicted = true)
        composeRule.onAllNodesWithContentDescription(removedDescription).assertCountEquals(1)
        composeRule.onNodeWithContentDescription(removedDescription).assertTextEquals(removedLabel)
    }

    @Test fun anActiveMembershipShowsNoStatusLabel() {
        render(evicted = false)
        composeRule.onNodeWithText(removedLabel).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(removedDescription).assertDoesNotExist()
    }

    @Test fun evictionStatusCoexistsWithThePinnedMarker() {
        render(evicted = true, pinned = true)
        composeRule.onNodeWithText(removedLabel).assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.chat_pinned_badge)).assertExists()
    }

    @Test fun aPendingInviteKeepsTheInvitedBadgeAndNoEvictionStatus() {
        render(evicted = true, pendingConfirmation = true)
        composeRule.onNodeWithContentDescription(context.getString(R.string.invitation_pending)).assertExists()
        composeRule.onNodeWithText(removedLabel).assertDoesNotExist()
    }

    @Test fun onlyAnEvictionCountsAsRemoved() {
        assertTrue(chatListItemEvicted(item(group = SelfMembershipFfi.REMOVED)))
        assertTrue(chatListItemEvicted(item(row = SelfMembershipFfi.REMOVED)))
        assertFalse(chatListItemEvicted(item(group = SelfMembershipFfi.LEFT, row = SelfMembershipFfi.LEFT)))
        assertFalse(chatListItemEvicted(item()))
    }

    @Test fun anUnprojectedRowFallsBackToTheReconciledGroupMembership() {
        assertTrue(chatListItemEvicted(item(group = SelfMembershipFfi.REMOVED, projected = false)))
        assertFalse(chatListItemEvicted(item(projected = false)))
    }

    private fun render(
        evicted: Boolean,
        pinned: Boolean = false,
        pendingConfirmation: Boolean = false,
    ) {
        composeRule.setContent {
            MaterialTheme {
                Surface {
                    Row {
                        ChatRowSupportingMetadata(
                            pendingConfirmation = pendingConfirmation,
                            rowHasUnread = false,
                            rowUnreadCount = 0uL,
                            unreadMention = false,
                            actionColors = null,
                            pinned = pinned,
                            evicted = evicted,
                        )
                    }
                }
            }
        }
    }

    private fun item(
        group: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        row: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        projected: Boolean = true,
    ): ChatListItem =
        ChatListItem(
            group = groupRecord(group),
            latest = null,
            otherMemberAccount = null,
            memberCount = 3,
            memberSnapshot = null,
            projection = if (projected) projectedRow(row) else null,
        )

    private fun projectedRow(selfMembership: SelfMembershipFfi) =
        UiOtherFixtures.chatListRow("g1", "Group").copy(updatedAt = 1uL, selfMembership = selfMembership)

    private fun groupRecord(selfMembership: SelfMembershipFfi) =
        UiOtherFixtures.groupRecord("g1", "nostr-g1").copy(
            endpoint = "endpoint-g1",
            encryptedMedia = encryptedMedia(),
            selfMembership = selfMembership,
        )

    private fun encryptedMedia() = UiOtherFixtures.encryptedMedia("https://blossom.primal.net")
}
