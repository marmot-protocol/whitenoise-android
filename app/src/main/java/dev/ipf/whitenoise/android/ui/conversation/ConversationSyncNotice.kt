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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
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
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activity
import dev.ipf.whitenoise.android.state.hasNotice
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * The one line a conversation shows about its sync. [details] opens the recovery card in a sheet; [activity] is
 * a stall or delay that the sheet explains alongside the recovery card.
 */
internal data class ConversationSyncNotice(
    @param:StringRes val message: Int,
    val indicator: GroupSyncIndicator,
    val details: Boolean = false,
    val activity: GroupSyncIndicator? = null,
)

/**
 * Chooses the conversation's sync line. A recovery fact (parked convergence, failed automatic rejoin, or a history
 * notice) outranks active warnings. When the transcript is empty the recovery card is already in view.
 * An unrecoverable group already explains itself.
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
): ConversationSyncNotice? {
    if (unrecoverable) return null
    val recoveryMessage =
        when {
            convergenceParked -> R.string.group_convergence_parked
            status?.automaticRecoveryFailed == true -> R.string.group_recovery_automatic_failed
            hasNotice || status?.historyMayBeIncomplete == true -> R.string.group_sync_may_be_missing
            else -> null
        }
    val cardInView = transcriptEmpty && cardVisible
    return when {
        recoveryMessage != null && !cardInView ->
            ConversationSyncNotice(recoveryMessage, GroupSyncIndicator.MayBeMissing, cardVisible, activity)
        activity != null -> ConversationSyncNotice(activity.message, activity)
        else -> null
    }
}

/**
 * The chat's lasting notices under the top bar: its sync line, then the admin's linked-devices banner, which steps
 * aside while the sync line shows.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatTopNotices(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    navigationState: ConversationNavigationState,
    renderedTimeline: List<TimelineMessage>,
) {
    val searchOpen = navigationState.searchOpen
    val sync = appState.runtimeMirrors.groupSync
    val facts = sync.factsFor(controller.conversationAccountRef)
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
        ).takeUnless { searchOpen }
    var detailsOpen by rememberSaveable(groupIdHex) { mutableStateOf(false) }
    // The sheet closes when there is nothing left to show in it.
    LaunchedEffect(notice?.details) { if (notice?.details != true) detailsOpen = false }
    notice?.let { ConversationSyncStrip(it, onDetails = { detailsOpen = true }) }
    if (detailsOpen && notice?.details == true) {
        ConversationSyncDetailsSheet(activity = notice.activity, onDismiss = { detailsOpen = false }) {
            ConversationGroupRecoveryCard(controller, appState)
        }
    }
    AccountDevicesReadyNotice(controller, appState, searchOpen, syncNoticeShown = notice != null)
}

/** One line under the top bar: a state glyph, the message, and Details when the recovery card has more. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationSyncStrip(
    notice: ConversationSyncNotice,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("conversation.sync.notice"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = amoledOutlineBorder(),
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = if (notice.details) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GroupSyncGlyph(notice.indicator)
            Text(
                stringResource(notice.message),
                style = MaterialTheme.typography.bodyMedium,
                // Announced when the state changes, without moving focus.
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(vertical = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (notice.details) {
                TextButton(onClick = onDetails, modifier = Modifier.testTag("conversation.sync.details")) {
                    Text(stringResource(R.string.details))
                }
            }
        }
    }
}

/** The recovery card in a sheet, with any active stall or delay warning. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun ConversationSyncDetailsSheet(
    activity: GroupSyncIndicator?,
    onDismiss: () -> Unit,
    card: @Composable () -> Unit,
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss) {
        WhiteNoiseSheetHeader(stringResource(R.string.details), onClose = onDismiss)
        Column(Modifier.fadingVerticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            activity?.let { live ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSheetInset, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GroupSyncGlyph(live)
                    Text(stringResource(live.message), style = MaterialTheme.typography.bodyMedium)
                }
            }
            card()
        }
    }
}

/** The message for this sync warning. */
@get:StringRes
private val GroupSyncIndicator.message: Int
    get() =
        when (this) {
            GroupSyncIndicator.MayBeMissing -> R.string.group_sync_may_be_missing
            GroupSyncIndicator.Stalled -> R.string.group_sync_stalled
            GroupSyncIndicator.Delayed -> R.string.group_sync_delayed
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
