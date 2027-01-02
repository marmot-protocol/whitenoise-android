package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.marmotkit.SiblingChatRecoveryTriggerFfi
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Exercises the conversation warning from native event projection through the actual Android details sheet. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationSyncNoticeAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Catch-up and refusals stay quiet. A native stall opens Details until the affected chat progresses. */
    @Test
    fun catchUpAndRefusalsStayQuietUntilStallThenProgressDismissesDetails() {
        val activity = composeRule.activity
        val preferencesName = "conversation-sync-${System.nanoTime()}"
        val controller =
            composeRule.runOnUiThread {
                val group = conversationTimelineTestGroup()
                val scripts = ScriptedConversationLiveSubscriptions(emptyList(), group)
                val preferences = activity.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
                val appState = conversationTimelineTestAppState(scripts.subscriptions, preferences = preferences)
                ConversationController(appState, group)
            }
        val appState = controller.appState
        val sync = appState.runtimeMirrors.groupSync
        val stall = activity.getString(R.string.group_sync_stalled)
        val detailsTitle = activity.getString(R.string.group_sync_details)
        val explanation = activity.getString(R.string.group_sync_stalled_explanation)
        try {
            val navigation = ConversationNavigationState(null, ConversationSurfaceState())
            composeRule.setContent {
                LaunchedEffect(sync) {
                    sync.runReads(ConversationTimelineTestIds.ACCOUNT_REF) {
                        AccountRecoveryStatusFfi(listOf(ConversationTimelineTestIds.GROUP_ID), false, emptyList())
                    }
                }
                WhiteNoiseTheme {
                    ChatTopNotices(controller, appState, navigation, emptyList())
                }
            }

            composeRule.waitUntil { sync.factsFor(ConversationTimelineTestIds.ACCOUNT_REF)?.catchingUp == true }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
            composeRule.runOnIdle { sync.onRuntimeEvent(refusal("transport_deferred_capacity")) }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
            composeRule.runOnIdle { sync.onRuntimeEvent(refusal("transport_deferred_retry_budget")) }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()

            composeRule.runOnIdle { sync.onRuntimeEvent(stallEscalated()) }
            composeRule.onNodeWithText(stall).assertIsDisplayed()
            composeRule.onNodeWithTag("conversation.sync.details").performClick()
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            composeRule.onNode(hasText(explanation) and hasAnyAncestor(hasTestTag("sheet.surface"))).assertIsDisplayed()
            composeRule.onNodeWithText(activity.getString(R.string.retry)).assertDoesNotExist()

            val progress = GroupEventKindFfi.EpochChanged(7uL, 8uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(progress, groupId = "dd".repeat(32))) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            val olderEpoch = GroupEventKindFfi.EpochChanged(5uL, 6uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(olderEpoch)) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            val equalEpoch = GroupEventKindFfi.EpochChanged(6uL, 7uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(equalEpoch)) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(progress)) }
            composeRule.onNodeWithText(detailsTitle).assertDoesNotExist()
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
        } finally {
            composeRule.runOnIdle {
                controller.onCleared()
                activity.deleteSharedPreferences(preferencesName)
            }
        }
    }

    /** A populated chat exposes a pending offer and its warnings from the latest messages. */
    @Test
    fun loadedChatOpensTheOfferWarningsFromItsSyncNotice() {
        val activity = composeRule.activity
        val preferencesName = "conversation-repair-${System.nanoTime()}"
        val record = timelineRecord("ab".repeat(32), timelineAt = 1uL)
        val message =
            TimelineMessage(
                record.messageIdHex,
                TimelineProjector.toAppMessageRecord(record),
                MessageStatus.Received,
            )
        val offerStatus = pendingRepairOffer(ConversationTimelineTestIds.GROUP_ID)
        val currentStatus = AtomicReference(Result.success(offerStatus))
        val controller = frozenRepairController(preferencesName, currentStatus)
        try {
            val navigation = ConversationNavigationState(null, ConversationSurfaceState())
            composeRule.setContent {
                LaunchedEffect(controller) { controller.groupRecovery.refreshGroupRecoveryStatus() }
                WhiteNoiseTheme {
                    ChatTopNotices(controller, controller.appState, navigation, listOf(message))
                }
            }

            val offer = activity.getString(R.string.chat_repair_review)
            val reviewButton = hasText(offer) and hasClickAction()
            composeRule.onNodeWithText(offer).assertIsDisplayed()
            composeRule.onNodeWithTag("conversation.sync.details").performClick()
            checkOfferWarning(reviewButton)

            /** Publishes a scripted status through the controller's normal refresh path. */
            fun updateStatus(result: Result<GroupRecoveryStatusFfi>) {
                currentStatus.set(result)
                composeRule.runOnIdle {
                    controller.appState.launchMutation { controller.groupRecovery.refreshGroupRecoveryStatus() }
                }
            }

            val sheet = hasAnyAncestor(hasTestTag("sheet.surface"))
            updateStatus(Result.failure(MarmotKitException.TransportClosed()))
            composeRule.waitUntil(timeoutMillis = 5_000) { controller.groupRecoveryReadFailed }
            composeRule.onNode(reviewButton).assertDoesNotExist()
            currentStatus.set(Result.success(offerStatus))
            composeRule.onNode(hasText(activity.getString(R.string.retry)) and sheet).performClick()
            composeRule.waitUntil { !controller.groupRecoveryReadFailed }
            composeRule.onNode(reviewButton).assertIsDisplayed()

            val sibling = checkNotNull(offerStatus.siblingRecovery)
            val granted = offerStatus.copy(siblingRecovery = sibling.copy(state = SiblingChatRecoveryStateFfi.GRANTED))
            updateStatus(Result.success(granted))
            composeRule.waitUntil { controller.groupRecoveryStatus == granted }
            composeRule.onNode(hasText(activity.getString(R.string.chat_repair_running)) and sheet).assertIsDisplayed()

            val inviter = "dc".repeat(32)
            val ready =
                granted.copy(
                    siblingRecovery = sibling.copy(state = SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION),
                    rejoinInvitations = listOf(GroupRejoinInvitationFfi("welcome", inviter, 1uL, "token")),
                )
            updateStatus(Result.success(ready))
            composeRule.waitUntil { controller.groupRecoveryStatus == ready }
            val restore =
                activity.getString(
                    R.string.group_recovery_review_invitation_from,
                    controller.appState.displayName(inviter),
                )
            composeRule.onNode(hasText(restore) and sheet).assertIsDisplayed()
        } finally {
            composeRule.runOnIdle {
                controller.onCleared()
                activity.deleteSharedPreferences(preferencesName)
            }
        }
    }

    /** Reads the disclosure before Repair and checks that Back leaves the current offer available. */
    private fun checkOfferWarning(reviewButton: SemanticsMatcher) {
        val activity = composeRule.activity
        composeRule.onNode(reviewButton).performClick()
        composeRule.onNodeWithText(activity.getString(R.string.chat_repair_offer_title)).assertIsDisplayed()
        val warningText = activity.getString(R.string.chat_repair_offer_delivery_warning)
        val repairLabel = activity.getString(R.string.chat_repair_confirm)
        val warning = composeRule.onNodeWithText(warningText).assertIsDisplayed()
        val repair = composeRule.onNodeWithText(repairLabel).assertIsDisplayed()
        assertTrue(warning.getUnclippedBoundsInRoot().bottom <= repair.getUnclippedBoundsInRoot().top)
        Espresso.pressBack()
        composeRule.onNodeWithText(repairLabel).assertDoesNotExist()
        composeRule.onNode(reviewButton).assertIsDisplayed()
    }

    /** A loaded chat with no composer can still receive and refresh a repair offer. */
    private fun frozenRepairController(
        preferencesName: String,
        status: AtomicReference<Result<GroupRecoveryStatusFfi>>,
    ): ConversationController {
        val activity = composeRule.activity
        return composeRule.runOnUiThread {
            val group = conversationTimelineTestGroup().copy(unrecoverable = true)
            val scripts = ScriptedConversationLiveSubscriptions(emptyList(), group)
            val preferences = activity.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
            val appState = conversationTimelineTestAppState(scripts.subscriptions, preferences = preferences)
            ConversationController(
                appState,
                group,
                groupRecoveryStatusReader = { _, _ -> status.get().getOrThrow() },
                historyNoticesReader = { emptyList() },
            )
        }
    }

    /** The pending case can warn about delivery even without concrete missing message IDs. */
    private fun pendingRepairOffer(groupId: String) =
        GroupRecoveryStatusFfi(
            groupIdHex = groupId,
            automaticRecoveryFailed = false,
            pendingReinvites = 0u,
            failedReinvites = 0u,
            rejoinInvitations = emptyList(),
            historyMayBeIncomplete = false,
            siblingRecovery =
                SiblingChatRecoveryStatusFfi(
                    state = SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION,
                    trigger = SiblingChatRecoveryTriggerFfi.MANUAL,
                    startedAt = 1uL,
                    updatedAt = 2uL,
                    confirmedMissingOwnMessageIds = emptyList(),
                    deliveryUnverified = true,
                    requiresAdminResync = false,
                ),
        )

    /** Reports a confirmed stall at the fixture group's current epoch. */
    private fun stallEscalated() =
        MarmotEventFfi.EpochStallEscalated(
            ConversationTimelineTestIds.ACCOUNT_ID,
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
            7uL,
            3u,
        )

    /** Reports one delivery refusal using the reason supplied by the runtime. */
    private fun refusal(resource: String): MarmotEventFfi.GroupEvent {
        val kind = GroupEventKindFfi.TransportObjectResourceRefused("message", resource)
        return groupEvent(kind)
    }

    /** Targets the fixture account and defaults to the conversation shown on screen. */
    private fun groupEvent(
        kind: GroupEventKindFfi,
        groupId: String = ConversationTimelineTestIds.GROUP_ID,
    ) = MarmotEventFfi.GroupEvent(
        ConversationTimelineTestIds.ACCOUNT_ID,
        ConversationTimelineTestIds.ACCOUNT_REF,
        groupId,
        kind,
    )
}
