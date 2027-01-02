package dev.ipf.whitenoise.android.ui.conversation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activity
import dev.ipf.whitenoise.android.state.chatRepairOfferFailed
import dev.ipf.whitenoise.android.state.hasNotice
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * The conversation's sync line and the information available in its details sheet.
 */
internal data class ConversationSyncNotice(
    @param:StringRes val message: Int,
    val indicator: GroupSyncIndicator,
    val showRecoveryCard: Boolean = false,
    val activity: GroupSyncIndicator? = null,
) {
    val hasDetails: Boolean get() = showRecoveryCard || activity == GroupSyncIndicator.Stalled
}

/**
 * Chooses the conversation's sync line. A pending offer or other recovery fact outranks a live stall.
 * When the transcript is empty the recovery card is already in view.
 * Unrecoverable chats only show the repair decision or its status here.
 */
@Suppress("LongParameterList") // Each input is one independently owned fact.
internal fun conversationSyncNotice(
    activity: GroupSyncIndicator?,
    hasNotice: Boolean,
    status: GroupRecoveryStatusFfi?,
    convergenceParked: Boolean,
    cardVisible: Boolean,
    transcriptEmpty: Boolean,
    unrecoverable: Boolean = false,
    readFailed: Boolean = false,
    offerFailed: Boolean = false,
): ConversationSyncNotice? {
    val repairNotice = if (cardVisible) status.conversationRepairNotice(readFailed, offerFailed) else null
    if (unrecoverable && (repairNotice == null || transcriptEmpty)) return null
    val recoveryMessage = repairNotice ?: status.conversationRecoveryMessage(convergenceParked, hasNotice)
    val cardInView = transcriptEmpty && cardVisible
    return when {
        recoveryMessage != null && !cardInView ->
            ConversationSyncNotice(
                recoveryMessage,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = cardVisible,
                activity = activity,
            )
        activity == GroupSyncIndicator.Stalled ->
            ConversationSyncNotice(R.string.group_sync_stalled, activity, activity = activity)
        else -> null
    }
}

/** Selects the sync message from recovery facts unrelated to a pending repair. */
@StringRes
private fun GroupRecoveryStatusFfi?.conversationRecoveryMessage(
    convergenceParked: Boolean,
    hasNotice: Boolean,
): Int? =
    when {
        convergenceParked -> R.string.group_convergence_parked
        this?.automaticRecoveryFailed == true -> R.string.group_recovery_automatic_failed
        hasNotice || this?.historyMayBeIncomplete == true -> R.string.group_sync_may_be_missing
        else -> null
    }

/** A repair's unread status or refused decision takes priority over its progress. */
@StringRes
private fun GroupRecoveryStatusFfi?.conversationRepairNotice(
    readFailed: Boolean,
    offerFailed: Boolean,
): Int? {
    val message = conversationRepairMessage()
    return when {
        readFailed && (message != null || offerFailed) -> R.string.group_recovery_check_failed
        offerFailed -> R.string.chat_repair_offer_failed
        else -> message
    }
}

/** The repair action or progress that stays available until the second decision is ready. */
@StringRes
internal fun GroupRecoveryStatusFfi?.conversationRepairMessage(): Int? =
    when (this?.siblingRecovery?.state) {
        SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION -> R.string.chat_repair_review
        SiblingChatRecoveryStateFfi.GRANTED -> R.string.chat_repair_running
        SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION ->
            if (rejoinInvitations.isEmpty()) R.string.chat_repair_running else R.string.chat_repair_needs_confirmation
        else -> null
    }

/** The chat's lasting notices under the top bar: an unreadable hide list, then its sync line. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatTopNotices(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    navigationState: ConversationNavigationState,
    renderedTimeline: List<TimelineMessage>,
) {
    HiddenListNoticeHost(controller, appState)
    val searchOpen = navigationState.searchOpen
    val sync = appState.runtimeMirrors.groupSync
    val accountRef = controller.conversationAccountRef
    val facts = sync.factsFor(accountRef)
    val groupIdHex = controller.group.groupIdHex
    val cardVisible = controller.conversationGroupRecoveryRowVisible()
    val notice =
        conversationSyncNotice(
            activity = facts.activity(groupIdHex, sync.now),
            hasNotice = facts.hasNotice(groupIdHex),
            status = controller.groupRecoveryStatus,
            convergenceParked = controller.groupConvergenceParked,
            cardVisible = cardVisible,
            transcriptEmpty = renderedTimeline.isEmpty(),
            unrecoverable = controller.group.unrecoverable,
            readFailed = controller.groupRecoveryReadFailed,
            offerFailed = controller.groupRecovery.chatRepairOfferFailed,
        ).takeUnless { searchOpen || accountRef != appState.activeAccountRef }
    ConversationSyncNoticeHost(accountRef, groupIdHex, notice) {
        ConversationGroupRecoveryCard(controller, appState)
    }
}

/** Details belong to the current account and chat and close when the notice can no longer explain them. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationSyncNoticeHost(
    accountRef: String?,
    groupIdHex: String,
    notice: ConversationSyncNotice?,
    recoveryCard: @Composable () -> Unit,
) {
    val hasDetails = notice?.hasDetails == true
    var detailsOpen by remember(accountRef, groupIdHex, hasDetails) { mutableStateOf(false) }
    notice?.let { ConversationSyncStrip(it, onDetails = { detailsOpen = true }) }
    if (detailsOpen && notice?.hasDetails == true) {
        ConversationSyncDetailsSheet(activity = notice.activity, onDismiss = { detailsOpen = false }) {
            if (notice.showRecoveryCard) recoveryCard()
        }
    }
}

/** One line under the top bar with a visible Details action when there is more to show. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationSyncStrip(
    notice: ConversationSyncNotice,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConversationNoticeStrip(
        message = stringResource(notice.message),
        modifier = modifier.testTag("conversation.sync.notice"),
        glyph = { GroupSyncGlyph(notice.indicator) },
        onDetails = onDetails.takeIf { notice.hasDetails },
        detailsTag = "conversation.sync.details",
    )
}

/** The shared line for a lasting chat notice. Its Details action shows only with something to open. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationNoticeStrip(
    message: String,
    onDetails: (() -> Unit)?,
    detailsTag: String,
    modifier: Modifier = Modifier,
    glyph: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = amoledOutlineBorder(),
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = if (onDetails != null) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            glyph()
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                // Announced when the state changes, without moving focus.
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (onDetails != null) {
                TextButton(onClick = onDetails, modifier = Modifier.testTag(detailsTag)) {
                    Text(stringResource(R.string.details))
                }
            }
        }
    }
}

/** Details for an active stall, a recovery card, or both. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun ConversationSyncDetailsSheet(
    activity: GroupSyncIndicator?,
    onDismiss: () -> Unit,
    card: @Composable () -> Unit,
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss) {
        WhiteNoiseSheetHeader(stringResource(R.string.group_sync_details), onClose = onDismiss)
        Column(Modifier.fadingVerticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            if (activity == GroupSyncIndicator.Stalled) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSheetInset, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GroupSyncGlyph(activity)
                    Text(
                        stringResource(R.string.group_sync_stalled_explanation),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            card()
        }
    }
}

/** A warning icon paired with visible text in the conversation. */
@Suppress("FunctionNaming")
@Composable
private fun GroupSyncGlyph(indicator: GroupSyncIndicator) {
    val scheme = MaterialTheme.colorScheme
    val missing = indicator == GroupSyncIndicator.MayBeMissing
    Icon(
        painter = painterResource(if (missing) R.drawable.ic_error else R.drawable.ic_warning),
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = if (missing) scheme.error else scheme.onSurfaceVariant,
    )
}
