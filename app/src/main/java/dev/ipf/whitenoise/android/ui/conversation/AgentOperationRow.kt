@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AgentOperationPresentation
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.formatAgentOperationArguments
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.hideMessageForMe
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.state.usesDirectTranscriptChrome
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.FollowedPersonAvatarFrame
import dev.ipf.whitenoise.android.ui.common.pressFeedbackInsideClip
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentAvatarPicture
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDeleteDialog
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.conversation.messages.senderAvatarPictureUrl
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

private val FAILURE_STATUSES = setOf("failed", "error", "cancelled", "canceled")
private val SUCCESS_STATUSES = setOf("completed", "complete", "finished", "success", "succeeded", "done")

private const val AGENT_OPERATION_ROW_WIDTH_FRACTION = 0.95f

internal fun shouldRenderDedicatedAgentOperationRow(
    projectedDeleted: Boolean,
    optimisticallyDeleted: Boolean,
    invalidated: Boolean,
): Boolean = !projectedDeleted && !optimisticallyDeleted && !invalidated

internal data class AgentOperationSenderPresentation(
    val name: String,
    val seed: String,
    val avatarUrl: String?,
    val allowRemoteFetch: Boolean = true,
    val showAvatar: Boolean = true,
    /** The decoded picture MarmotKit stores for the sender; while present the public [avatarUrl] is not fetched. */
    val picture: ImageBitmap? = null,
)

/** Renders the native operation with the viewer's actor presentation without changing its operation data. */
@Composable
internal fun AgentOperationTimelineRow(
    item: TimelineMessage,
    operation: AgentOperationPresentation,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    readOnly: Boolean = false,
) {
    val record = item.record
    val accountRef = controller.conversationAccountRef
    val mine = controller.isMessageMine(record)
    val senderName = appState.displayNameForAccount(accountRef, record.sender)
    val showSender = GroupProjector.shouldShowTranscriptSenderAvatar(controller.usesDirectTranscriptChrome, mine)
    val deleteCapability =
        if (readOnly) {
            MessageDeleteCapability(canDeleteForMe = false, canDeleteForEveryone = false)
        } else {
            controller.deleteCapabilityFor(record)
        }
    var deleteDialogOpen by rememberSaveable(record.messageIdHex) { mutableStateOf(false) }
    val senderPicture =
        if (showSender && !controller.hidesTranscriptSenderAvatars(appState)) {
            rememberAgentAvatarPicture(record.sender, controller, appState, WhiteNoiseSizes.AvatarSmall)
        } else {
            null
        }

    AgentOperationRow(
        messageId = record.messageIdHex,
        operation = operation,
        mine = mine,
        sender =
            if (showSender) {
                AgentOperationSenderPresentation(
                    name = senderName,
                    seed = record.sender,
                    avatarUrl = conversationSenderAvatarUrl(record.sender, controller, appState),
                    allowRemoteFetch = !controller.automaticMediaBlockedFor(record.sender),
                    showAvatar = !controller.hidesTranscriptSenderAvatars(appState),
                    picture = senderPicture,
                )
            } else {
                null
            },
        onSenderClick = { origin ->
            controller.openingProfile { appState.presentAccountProfileAsync(record.sender, origin = origin) }
        },
        onRequestDelete =
            if (deleteCapability.canDeleteAtAll) {
                { deleteDialogOpen = true }
            } else {
                null
            },
    )
    if (deleteDialogOpen) {
        AgentOperationDeleteDialog(
            record = record,
            controller = controller,
            appState = appState,
            capability = deleteCapability,
            mine = mine,
            senderDisplayName = senderName,
            onDismiss = { deleteDialogOpen = false },
        )
    }
}

@Composable
internal fun AgentOperationDeleteDialog(
    record: AppMessageRecordFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    capability: MessageDeleteCapability,
    mine: Boolean,
    senderDisplayName: String,
    onDismiss: () -> Unit,
) {
    var deleteInFlight by remember(record.messageIdHex) { mutableStateOf(false) }
    MessageDeleteDialog(
        capability = capability,
        mine = mine,
        senderDisplayName = senderDisplayName,
        deleteInFlight = deleteInFlight,
        onDeleteForEveryone = {
            if (!deleteInFlight) {
                deleteInFlight = true
                appState.launchMutation {
                    try {
                        if (controller.deleteMessage(record)) onDismiss()
                    } finally {
                        deleteInFlight = false
                    }
                }
            }
        },
        onDeleteForMe = {
            if (!deleteInFlight) {
                deleteInFlight = true
                appState.launchMutation {
                    try {
                        if (controller.hideMessageForMe(record.messageIdHex)) onDismiss()
                    } finally {
                        deleteInFlight = false
                    }
                }
            }
        },
        onDismissRequest = onDismiss,
    )
}

@Composable
internal fun AgentOperationRow(
    messageId: String,
    operation: AgentOperationPresentation,
    mine: Boolean = false,
    sender: AgentOperationSenderPresentation? = null,
    onSenderClick: ((Rect?) -> Unit)? = null,
    onRequestDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }
    val (senderModifier, senderClick) = rememberMeasuredControlClick { origin -> onSenderClick?.invoke(origin) }
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(AGENT_OPERATION_ROW_WIDTH_FRACTION),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (sender != null && sender.showAvatar) {
                val senderSpokenName = emojiPlainText(sender.name)
                FollowedPersonAvatarFrame(sender.seed, WhiteNoiseSizes.AvatarSmall) {
                    Box(
                        modifier =
                            if (onSenderClick != null) {
                                Modifier
                                    .then(senderModifier)
                                    .clip(CircleShape)
                                    .semantics { contentDescription = senderSpokenName }
                                    .clickable(
                                        onClickLabel = stringResource(R.string.chat_list_search_open_profile),
                                        role = Role.Button,
                                        onClick = senderClick,
                                    )
                            } else {
                                Modifier
                            },
                    ) {
                        Avatar(
                            title = sender.name,
                            seed = sender.seed,
                            size = WhiteNoiseSizes.AvatarSmall,
                            pictureUrl = senderAvatarPictureUrl(sender.avatarUrl, sender.picture),
                            picture = sender.picture,
                            pictureDomain = AvatarImageLoader.publicProfiles(),
                            allowRemoteFetch = sender.allowRemoteFetch,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                if (sender != null) {
                    AgentOperationSenderLabel(
                        name = sender.name,
                        clickable = !sender.showAvatar && onSenderClick != null,
                        senderModifier = senderModifier,
                        onSenderClick = senderClick,
                    )
                }
                AgentOperationChip(operation, expanded, { expanded = !expanded }, onRequestDelete, modifier)
            }
        }
    }
}

/** Compact tool-call chip with full wire details available on demand. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentOperationChip(
    operation: AgentOperationPresentation,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRequestDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val statusColor = agentOperationStatusColor(operation)
    val toggleLabel =
        stringResource(
            if (expanded) {
                R.string.group_system_hide_details
            } else {
                R.string.group_system_show_details
            },
        )
    val messageActionsLabel = stringResource(R.string.message_actions)
    val cardPress = remember { MutableInteractionSource() }
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .then(
                    if (operation.canExpand || onRequestDelete != null) {
                        // The highlight is drawn inside the Surface's clip, so the outline is not clipped twice.
                        Modifier.combinedClickable(
                            interactionSource = cardPress,
                            indication = null,
                            onClickLabel = toggleLabel.takeIf { operation.canExpand },
                            onLongClickLabel = messageActionsLabel.takeIf { onRequestDelete != null },
                            role = Role.Button,
                            onClick = { if (operation.canExpand) onToggle() },
                            onLongClick = onRequestDelete,
                        )
                    } else {
                        Modifier
                    },
                ),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.pressFeedbackInsideClip(cardPress).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AgentOperationHeader(
                operation = operation,
                expanded = expanded,
                statusColor = statusColor,
            )
            Text(
                text = operation.collapsedText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (expanded) {
                AgentOperationExpandedDetails(operation)
            }
        }
    }
}

/** The operation title row: status glyph, title and the expand control for a long-running agent step. */
@Composable
private fun AgentOperationHeader(
    operation: AgentOperationPresentation,
    expanded: Boolean,
    statusColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "⚙",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.clearAndSetSemantics { },
        )
        Text(
            text = operation.name ?: operation.eventType.orEmpty(),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        AgentOperationStatus(operation = operation, color = statusColor)
        if (operation.canExpand) {
            DisclosureChevron(expanded)
        }
    }
}

@Composable
private fun AgentOperationExpandedDetails(operation: AgentOperationPresentation) {
    AppDivider()
    operation.text.takeIf(String::isNotBlank)?.let { text ->
        AgentOperationDetail(
            label = stringResource(R.string.message),
            value = text,
        )
    }
    operation.preview?.let { preview ->
        AgentOperationDetail(
            label = stringResource(R.string.preview),
            value = preview,
        )
    }
    operation.argumentsJson?.let { arguments ->
        AgentOperationDetail(
            label = stringResource(R.string.details),
            value = remember(arguments) { formatAgentOperationArguments(arguments) },
        )
    }
    completionSummary(operation)?.let { summary ->
        AgentOperationDetail(
            label = stringResource(R.string.status),
            value = summary,
        )
    }
}

@Composable
private fun AgentOperationStatus(
    operation: AgentOperationPresentation,
    color: Color,
) {
    val label = operation.status ?: operation.ok?.let { if (it) "✓" else "✕" }
    if (label != null) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = "●", color = color, style = MaterialTheme.typography.labelSmall)
            Text(
                text = label,
                color = color,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AgentOperationDetail(
    label: String,
    value: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun agentOperationStatusColor(operation: AgentOperationPresentation): Color {
    val status = operation.status?.lowercase()
    return when {
        operation.ok == false -> MaterialTheme.colorScheme.error
        operation.ok == true -> MaterialTheme.colorScheme.primary
        status in FAILURE_STATUSES -> MaterialTheme.colorScheme.error
        status in SUCCESS_STATUSES -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

private fun completionSummary(operation: AgentOperationPresentation): String? =
    buildList {
        operation.status?.let(::add)
        operation.ok?.let { add(if (it) "✓" else "✕") }
        operation.durationMs?.let { add("$it ms") }
    }.joinToString(" · ").takeIf(String::isNotEmpty)
