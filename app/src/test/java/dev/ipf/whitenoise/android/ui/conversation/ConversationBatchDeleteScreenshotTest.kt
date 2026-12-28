package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.publishTimelineFromIndexes
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/** Captures the real transcript while its first batch-delete request is still in the native bridge. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
@OptIn(ExperimentalRoborazziApi::class)
class ConversationBatchDeleteScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule(timeFormat = "24")

    private val firstReply = CompletableDeferred<Unit>()
    private val nativeDeletes = CopyOnWriteArrayList<String>()

    /** Both selected bodies are gone and the composer is usable before the first reply. */
    @Test fun pendingBatchRestoresTheComposerBeforeNativeReply() {
        val fixture = fixture()
        try {
            showConversation(fixture)
            confirmBatchDelete()
            awaitConversationCondition { nativeDeletes.isNotEmpty() }

            composeRule.onNodeWithText(string(R.string.delete_for_everyone)).assertDoesNotExist()
            composeRule.onNodeWithText(string(R.string.peer_key_retry)).assertDoesNotExist()
            selectionDeleteButton.assertDoesNotExist()
            composeRule.onNodeWithText(FIRST_TEXT, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText(SECOND_TEXT, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText(RETAINED_TEXT, useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).assertIsDisplayed()
            composeRule.runOnIdle {
                assertEquals(1, nativeDeletes.size)
                assertTrue(fixture.controller.batchDeletePresentation.inFlight.value)
                assertEquals(
                    setOf(FIRST_ID, SECOND_ID),
                    fixture.controller.batchDeletePresentation.pendingIds.value,
                )
            }
            composeRule.onRoot().captureRoboImage("src/test/snapshots/conversation_batch_delete_pending.png")
        } finally {
            firstReply.complete(Unit)
            fixture.controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(fixture.subscriptions)
        }
    }

    /** A device-only row newer than an unrelated message must not shift the live anchor while a remote delete waits. */
    @Test fun pendingMixedBatchKeepsTheAnchorOnTheVisibleMessage() {
        val fixture = fixture(mixedScope = true)
        val evidence = ViewportEvidence()
        try {
            showConversation(fixture, evidence)
            composeRule.waitUntil(5_000) { evidence.newestVisibleMessageId == SECOND_ID }
            confirmBatchDelete()
            awaitConversationCondition { nativeDeletes.isNotEmpty() }

            composeRule.onNodeWithText(SECOND_TEXT, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText(RETAINED_TEXT, useUnmergedTree = true).assertIsDisplayed()
            composeRule.waitUntil(5_000) { evidence.newestVisibleMessageId == RETAINED_ID }
            composeRule.runOnIdle {
                assertEquals(listOf(FIRST_ID), nativeDeletes.toList())
                assertEquals(setOf(SECOND_ID), fixture.controller.batchDeletePresentation.pendingLocalHideIds.value)
                assertEquals(RETAINED_ID, evidence.latest?.anchor?.messageId)
            }
        } finally {
            firstReply.complete(Unit)
            fixture.controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(fixture.subscriptions)
        }
    }

    @Test
    fun successfulLocalHideStaysMaskedDuringDeferredTimelinePublication() {
        val fixture = fixture(mixedScope = true)
        val settlement = Job()
        try {
            showConversation(fixture)
            confirmBatchDelete()
            awaitConversationCondition { nativeDeletes.isNotEmpty() }
            composeRule.runOnIdle { fixture.controller.timelinePositionSettlementJob = settlement }
            firstReply.complete(Unit)
            awaitConversationCondition { !fixture.controller.batchDeletePresentation.inFlight.value }

            composeRule.runOnIdle {
                val controller = fixture.controller
                assertTrue(
                    controller.batchDeletePresentation.pendingLocalHideIds.value
                        .isEmpty(),
                )
                assertTrue(controller.timeline.any { it.record.messageIdHex == SECOND_ID })
                assertTrue(controller.visibleConversationTimeline().none { it.record.messageIdHex == SECOND_ID })
            }
            composeRule.onNodeWithText(SECOND_TEXT, useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithText(RETAINED_TEXT, useUnmergedTree = true).assertIsDisplayed()

            composeRule.runOnIdle {
                settlement.cancel()
                fixture.controller.publishTimelineFromIndexes()
                assertTrue(fixture.controller.timeline.none { it.record.messageIdHex == SECOND_ID })
            }
            composeRule.onNodeWithText(SECOND_TEXT, useUnmergedTree = true).assertDoesNotExist()
        } finally {
            settlement.cancel()
            firstReply.complete(Unit)
            fixture.controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(fixture.subscriptions)
        }
    }

    /** Uses the same selection menu, second-row checkbox and confirmation that a user touches. */
    private fun confirmBatchDelete() {
        composeRule.onNodeWithText(FIRST_TEXT, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.onNodeWithText(string(R.string.more_message_actions)).performScrollTo().performClick()
        composeRule.onNodeWithText(string(R.string.select)).performScrollTo().performClick()
        composeRule.onNodeWithContentDescription(SECOND_TEXT, substring = true).performClick()
        selectionDeleteButton.performClick()
        composeRule.onNodeWithText(string(R.string.delete_for_everyone)).performClick()
    }

    private val selectionDeleteButton: SemanticsNodeInteraction
        get() = composeRule.onNodeWithContentDescription(string(R.string.message_selection_action_delete))

    /** Waits for the normal roster and transcript reveal before beginning selection. */
    private fun showConversation(
        fixture: Fixture,
        evidence: ConversationScrollEvidenceSink? = null,
    ) {
        awaitConversationCondition { fixture.controller.timeline.size == 3 && fixture.controller.canSendMessages }
        composeRule.setFeatureShotContent {
            CompositionLocalProvider(LocalConversationScrollEvidenceSink provides evidence) {
                ConversationScreen(
                    appState = fixture.controller.appState,
                    chat = fixture.chat,
                    controller = fixture.controller,
                    onBack = {},
                )
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** Opens the production route with three settled rows, a verified roster, and no unread jump. */
    private fun fixture(mixedScope: Boolean = false): Fixture {
        val groupTemplate = conversationTimelineTestGroup()
        val group =
            groupTemplate.copy(
                name = "Weekend plans",
                admins = if (mixedScope) listOf(ConversationTimelineTestIds.SENDER_ID) else groupTemplate.admins,
            )
        val members = conversationTimelineMemberSnapshot()
        val roster = conversationTimelineGroupRoster()
        val records =
            listOf(
                timelineRecord(RETAINED_ID, if (mixedScope) 1_767_268_860uL else 1_767_268_800uL, RETAINED_TEXT),
                timelineRecord(FIRST_ID, if (mixedScope) 1_767_268_800uL else 1_767_268_860uL, FIRST_TEXT),
                timelineRecord(SECOND_ID, 1_767_268_920uL, SECOND_TEXT),
            ).map {
                if (mixedScope && it.messageIdHex == SECOND_ID) {
                    it
                } else {
                    it.copy(
                        direction = "sent",
                        sender = ConversationTimelineTestIds.ACCOUNT_ID,
                        recipientConfirmed = true,
                    )
                }
            }.sortedBy { it.timelineAt }
        val subscriptions =
            ScriptedConversationLiveSubscriptions(
                listOf(ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))),
                group,
            )
        val app = conversationTimelineTestAppState(subscriptions.subscriptions, marmotRuntime = heldDeleteRuntime())
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = SECOND_ID,
                lastReadTimelineAt = records.last().timelineAt,
            )
        val controller =
            ConversationController(
                appState = app,
                initialGroup = group,
                initialMemberSnapshot = members,
                initialChatListRow = projection,
                groupRosterReader = { _, _ ->
                    if (mixedScope) roster.copy(members = roster.members.map { it.copy(isAdmin = false) }) else roster
                },
                groupRecoveryStatusReader = { _, groupIdHex -> featureRecoveryStatus(groupIdHex) },
                startOnConstruction = true,
            )
        val chat = ChatListItem(group, null, null, 1, memberSnapshot = members, projection = projection)
        return Fixture(controller, chat, subscriptions)
    }

    /** Holds only the first bridge call. Releasing the gate also works if cleanup runs before dispatch. */
    private fun heldDeleteRuntime(): AppMarmotRuntime =
        AppMarmotRuntime(
            "batch-delete-screenshot",
            native { name, args ->
                when (name) {
                    "peerPqKeyAlerts" -> emptyList<PeerPqKeyAlertFfi>()
                    "deleteMessage" -> {
                        nativeDeletes += args[2] as String
                        if (nativeDeletes.size == 1) {
                            @Suppress("UNCHECKED_CAST")
                            val completion = args.last() as Continuation<Unit>
                            suspend { firstReply.await() }.startCoroutineUninterceptedOrReturn(completion)
                        } else {
                            Unit
                        }
                    }
                    else -> error("Unexpected native call in batch delete screenshot: $name")
                }
            },
        )

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private class ViewportEvidence : ConversationScrollEvidenceSink {
        @Volatile
        var latest: ConversationViewportEvidence? = null
            private set

        override fun onViewport(snapshot: ConversationViewportEvidence) {
            latest = snapshot
        }

        override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

        /** The newest actual message key, independent of the screen's reported logical anchor. */
        val newestVisibleMessageId: String?
            get() = latest?.visibleItems?.firstNotNullOfOrNull { conversationAnchorMessageId(it.key) }
    }

    private data class Fixture(
        val controller: ConversationController,
        val chat: ChatListItem,
        val subscriptions: ScriptedConversationLiveSubscriptions,
    )

    private companion object {
        val RETAINED_ID = "01".repeat(32)
        val FIRST_ID = "02".repeat(32)
        val SECOND_ID = "03".repeat(32)
        const val RETAINED_TEXT = "Meet at the trailhead at nine."
        const val FIRST_TEXT = "Saturday works for me."
        const val SECOND_TEXT = "I can bring coffee."
    }
}
