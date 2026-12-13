@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.UnsupportedEventSummary
import dev.ipf.whitenoise.android.core.summarizeUnsupportedEvent
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.usesDirectTranscriptChrome
import dev.ipf.whitenoise.android.ui.common.rememberedMessageBubbleTime
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii

internal const val UNSUPPORTED_EVENT_ROW_TAG = "unsupported-event-row"
internal const val UNSUPPORTED_EVENT_KIND_TAG = "unsupported-event-kind"
internal const val UNSUPPORTED_EVENT_LABEL_TAG = "unsupported-event-label"
internal const val UNSUPPORTED_EVENT_DETAILS_ACTION_TAG = "unsupported-event-details-action"

private val UNSUPPORTED_CARD_MAX_WIDTH = 312.dp
private val UNSUPPORTED_ICON_SIZE = 18.dp
private const val UNSUPPORTED_LABEL_MAX_LINES = 2

/** Whether an unsupported-event row is still live and should render its compact fallback card. */
internal fun isActiveUnsupportedEvent(
    item: TimelineMessage,
    controller: ConversationController,
): Boolean {
    val projectedDeleted = item.projected?.deleted == true
    val optimisticallyDeleted =
        MessageProjector.isDeleted(item.record.messageIdHex, controller.deletedMessageIds)
    val invalidated = item.projected?.invalidationStatus != null
    return !projectedDeleted && !optimisticallyDeleted && !invalidated
}

/** Scopes an open unsupported-event details sheet to the exact account, chat, and projected row. */
internal data class UnsupportedEventOwner(
    val accountRef: String?,
    val groupIdHex: String,
    val messageIdHex: String,
)

/**
 * Compact fallback row for an unfamiliar projected event kind received inside an encrypted chat (#5158).
 * Keeps the event's text and tags inert and opens details only via the deliberate Details action.
 */
@Composable
internal fun UnsupportedEventTimelineRow(
    item: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    modifier: Modifier = Modifier,
) {
    val mine = controller.isMessageMine(item.record)
    val summary = remember(item.record) { summarizeUnsupportedEvent(item.record) }
    val senderName =
        appState
            .contactDisplayNameCachedOrNull(controller.boundAccountRef, item.record.sender)
            ?.takeIf { it.isNotBlank() }
            ?: remember(item.record.sender) { IdentityFormatter.short(item.record.sender) }
    val showSenderName = !mine && !controller.usesDirectTranscriptChrome
    val timeLabel = rememberedMessageBubbleTime(item.record.recordedAt)
    val owner =
        remember(controller.boundAccountRef, controller.group.groupIdHex, item.record.messageIdHex) {
            UnsupportedEventOwner(
                accountRef = controller.boundAccountRef,
                groupIdHex = controller.group.groupIdHex,
                messageIdHex = item.record.messageIdHex,
            )
        }
    val host = LocalUnsupportedEventDetailsHost.current
    var localDetailsOpen by remember(owner) { mutableStateOf(false) }

    UnsupportedEventCardLayout(
        summary = summary,
        mine = mine,
        senderName = senderName.takeIf { showSenderName },
        timeLabel = timeLabel,
        onViewDetails = {
            if (host != null) {
                host.show(owner, item)
            } else {
                localDetailsOpen = true
            }
        },
        modifier = modifier,
    )

    if (host == null && localDetailsOpen) {
        val localHost = remember(owner) { UnsupportedEventDetailsHostState().apply { show(owner, item) } }
        UnsupportedEventDetailsHost(
            host = localHost,
            controller = controller,
            appState = appState,
            onDismissed = { localDetailsOpen = false },
        )
    }
}

/** Pure monochrome Material 3 card layout for an unsupported timeline event, reusable in screenshot baselines. */
@Composable
internal fun UnsupportedEventCardLayout(
    summary: UnsupportedEventSummary,
    mine: Boolean,
    senderName: String?,
    timeLabel: String,
    onViewDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.spaceMd, vertical = Dimens.spaceXs)
                .testTag(UNSUPPORTED_EVENT_ROW_TAG),
        contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Column(
            modifier = Modifier.widthIn(max = UNSUPPORTED_CARD_MAX_WIDTH),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
            if (!senderName.isNullOrBlank()) {
                Text(
                    text = senderName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = Dimens.spaceSm, bottom = Dimens.spaceXs),
                )
            }
            Surface(
                shape = RoundedCornerShape(Radii.md),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                UnsupportedEventCardBody(
                    summary = summary,
                    timeLabel = timeLabel,
                    onViewDetails = onViewDetails,
                )
            }
        }
    }
}

@Composable
private fun UnsupportedEventCardBody(
    summary: UnsupportedEventSummary,
    timeLabel: String,
    onViewDetails: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = Dimens.spaceMd, vertical = Dimens.spaceSm),
    ) {
        UnsupportedEventCardHeader(summary.kind)
        summary.label?.let { label ->
            Spacer(Modifier.height(Dimens.spaceXs))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = UNSUPPORTED_LABEL_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(UNSUPPORTED_EVENT_LABEL_TAG),
            )
        }
        Spacer(Modifier.height(Dimens.spaceXs))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(
                onClick = onViewDetails,
                contentPadding = PaddingValues(horizontal = Dimens.spaceSm, vertical = 0.dp),
                modifier = Modifier.testTag(UNSUPPORTED_EVENT_DETAILS_ACTION_TAG),
            ) {
                Text(stringResource(R.string.unsupported_event_view_details))
            }
            Text(
                text = timeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun UnsupportedEventCardHeader(kind: ULong) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_info),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(UNSUPPORTED_ICON_SIZE),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.unsupported_event_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.unsupported_event_kind, kind.toLong()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(UNSUPPORTED_EVENT_KIND_TAG),
            )
        }
    }
}
