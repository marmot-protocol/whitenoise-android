package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_BOTTOM_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.conversationControllerComposerGate
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The conversation screen's own bottom bar announces only a notice that replaces a composer the person saw. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationComposerNoticeAnnouncementTest {
    @get:Rule val rule = createComposeRule()

    private val removedText =
        ApplicationProvider.getApplicationContext<Context>().getString(R.string.you_are_no_longer_a_member)
    private val inBar = hasAnyAncestor(hasTestTag(CONVERSATION_BOTTOM_BAR_TAG))

    /** Removal while the verified composer shows makes the rendered bar, already on screen, a polite live region. */
    @Test
    fun removalWhileTheVerifiedComposerShowsIsAnnouncedFromTheConversationBar() {
        val controller = controller(CompletableDeferred(conversationTimelineGroupRoster()))
        try {
            awaitConversationCondition { controller.membersVerified }
            showConversation(controller, notificationOpenRequestId = 0L)
            assertComposerShown()
            val barId = bar().id
            assertNull("the composer itself is not a live region", liveRegion())

            rule.runOnIdle { controller.markActiveAccountRemovedFromMembers(ConversationTimelineTestIds.ACCOUNT_REF) }

            noticeInBar().assertExists()
            assertEquals("the live region must be the bar that was already on screen", barId, bar().id)
            assertEquals(LiveRegionMode.Polite, liveRegion())
        } finally {
            controller.onCleared()
        }
    }

    /** A chat opened from a notification shows the composer before its member list is checked, then stays quiet. */
    @Test
    fun noticeThatReplacesAComposerBeforeVerificationStaysQuiet() {
        val controller = controller(CompletableDeferred())
        try {
            showConversation(controller, notificationOpenRequestId = 1L)
            assertFalse(controller.membersVerified)
            assertEquals(ComposerGate.COMPOSER, conversationControllerComposerGate(controller, 1L))
            assertComposerShown()

            rule.runOnIdle { controller.markActiveAccountRemovedFromMembers(ConversationTimelineTestIds.ACCOUNT_REF) }

            noticeInBar().assertExists()
            assertNull("opening a chat already left must read its notice in order, not announce it", liveRegion())
        } finally {
            controller.onCleared()
        }
    }

    /** Asserts that the bar holds an editable composer field. */
    private fun assertComposerShown() {
        rule.onNode(hasSetTextAction() and inBar, useUnmergedTree = true).assertExists()
    }

    /** The removed-member notice inside the conversation bar. */
    private fun noticeInBar() = rule.onNode(hasText(removedText) and inBar, useUnmergedTree = true)

    /** The conversation bar's semantics node. */
    private fun bar(): SemanticsNode = rule.onNodeWithTag(CONVERSATION_BOTTOM_BAR_TAG).fetchSemanticsNode()

    /** The conversation bar's live-region mode, or null when it is not a live region. */
    private fun liveRegion(): LiveRegionMode? = bar().config.getOrNull(SemanticsProperties.LiveRegion)

    /** Renders the production conversation screen for [controller], as a notification opens it when the id is set. */
    private fun showConversation(
        controller: ConversationController,
        notificationOpenRequestId: Long,
    ) {
        rule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(
                    appState = controller.appState,
                    chat =
                        ChatListItem(
                            group = controller.group,
                            latest = null,
                            otherMemberAccount = null,
                            memberCount = 1,
                            memberSnapshot = controller.initialMemberSnapshot,
                            projection =
                                notificationChatListRow().copy(
                                    unreadCount = 0uL,
                                    hasUnread = false,
                                    firstUnreadMessageIdHex = null,
                                    lastReadMessageIdHex = "row-$ROW_COUNT",
                                    lastReadTimelineAt = ROW_COUNT.toULong(),
                                ),
                        ),
                    controller = controller,
                    onBack = {},
                    notificationOpenRequestId = notificationOpenRequestId,
                )
            }
        }
        rule.waitForIdle()
    }

    /** A started group controller whose member list is verified only once [roster] completes. */
    private fun controller(roster: CompletableDeferred<GroupRosterFfi>): ConversationController {
        val group = conversationTimelineTestGroup()
        val subscription =
            ScriptedConversationTimelineSubscription(
                timelinePage(*(1..ROW_COUNT).map { timelineRecord("row-$it", it.toULong()) }.toTypedArray()),
            )
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> roster.await() },
                groupRecoveryStatusReader = { _, groupIdHex ->
                    GroupRecoveryStatusFfi(
                        groupIdHex = groupIdHex,
                        automaticRecoveryFailed = false,
                        pendingReinvites = 0u,
                        failedReinvites = 0u,
                        rejoinInvitations = emptyList(),
                    )
                },
                startOnConstruction = true,
            )
        awaitConversationCondition {
            controller.timeline.size == ROW_COUNT &&
                controller.hasPublishedAuthoritativeTimeline &&
                controller.groupRecoveryStatus != null
        }
        return controller
    }

    private companion object {
        const val ROW_COUNT = 20
    }
}
