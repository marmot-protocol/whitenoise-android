@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.core.os.ConfigurationCompat
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ContentReportFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.MessageStatusLabels
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.labelFor
import dev.ipf.whitenoise.android.state.reportReasonLabel
import dev.ipf.whitenoise.android.state.shouldShowOriginalTimestamp
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.MarkdownTimestampText
import dev.ipf.whitenoise.android.ui.common.AdaptiveContent
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.group.groupMemberRowKeys
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import java.time.ZoneId
import java.util.Locale

internal const val MESSAGE_DETAILS_TAG = "message.details"
internal const val MESSAGE_DETAILS_LIST_TAG = "message.details.list"
internal const val MESSAGE_FACTS_TAG = "message.facts"

/** One person an outgoing message was delivered to. Only a composed row calls [identity] for the name and picture. */
internal class MessageDetailsRecipient(
    val key: String,
    val identity: () -> MessageRecipientIdentity,
)

/** The name and picture a delivery row shows for one recipient. */
internal data class MessageRecipientIdentity(
    val title: String,
    val seed: String,
    val avatarUrl: String?,
    val allowRemoteAvatarFetch: Boolean = true,
)

/** Outgoing messages list the other members as recipients; incoming ones show the sender instead. */
internal fun messageDetailsRecipients(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    mine: Boolean,
): List<MessageDetailsRecipient> {
    if (!mine) return emptyList()
    val self = appState.activeAccount?.accountIdHex
    val members = controller.presentedMembers.filterNot { it.memberIdHex.equals(self, ignoreCase = true) }
    return members.zip(groupMemberRowKeys(members)) { member, key ->
        MessageDetailsRecipient(key) { messageRecipientIdentity(controller, appState, member.memberIdHex) }
    }
}

/** Resolves one recipient's name and picture, failing closed for people whose media is blocked. */
private fun messageRecipientIdentity(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    memberIdHex: String,
): MessageRecipientIdentity {
    val allowRemote = !controller.automaticMediaBlockedFor(memberIdHex)
    return MessageRecipientIdentity(
        title = appState.displayName(memberIdHex),
        seed = memberIdHex,
        avatarUrl =
            allowedAvatarSource(
                appState.contactAvatarSource(memberIdHex, controller.boundAccountRef),
                allowRemoteFetch = allowRemote,
            ),
        allowRemoteAvatarFetch = allowRemote,
    )
}

/**
 * The prototype's Message details page: the message on its own card, the facts table, reactions and the
 * delivery list, presented full screen under the shared top bar with a Back arrow, as a pushed detail page.
 * Everything above the delivery list is one lazy item; each recipient is its own, so a large group builds only
 * the rows on screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
internal fun MessageDetailsScreen(
    record: AppMessageRecordFfi,
    status: MessageStatus,
    mine: Boolean,
    senderDisplayName: String,
    senderNpub: String,
    senderAvatarUrl: String?,
    reactions: List<ReactionTally>,
    recipients: List<MessageDetailsRecipient>,
    attachmentLabels: List<String>,
    onDismissRequest: () -> Unit,
    onCopy: (String) -> Unit,
    mentionDisplayName: ((String) -> String?)?,
    origin: Rect? = null,
    allowSenderRemoteAvatarFetch: Boolean = true,
    // MarmotKit 0.10.1 content reports against this message; null hides the section, an empty list shows
    // it still loading. Dismissal is offered only to admins, which the engine enforces as well.
    reports: List<ContentReportFfi>? = null,
    reporterName: (String) -> String = { it },
    canDismissReports: Boolean = false,
    onDismissReport: (ContentReportFfi) -> Unit = {},
) {
    val contentText =
        rememberMessageDetailsContentText(
            record = record,
            pollPreviewText = stringResource(R.string.poll_preview),
            mentionDisplayName = mentionDisplayName,
        )
    MeasuredPlaybackDialog(
        origin = origin,
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        WhiteNoiseScaffold(
            modifier = Modifier.fillMaxSize().testTag(MESSAGE_DETAILS_TAG),
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = { WhiteNoiseTopBar(title = stringResource(R.string.message_details), onBack = dismiss) },
        ) { padding ->
            AdaptiveContent(Modifier.fillMaxSize().padding(padding)) {
                WhiteNoiseLazyColumn(
                    modifier = Modifier.fillMaxSize().testTag(MESSAGE_DETAILS_LIST_TAG),
                    contentPadding = PaddingValues(WhiteNoiseSpacing.CompactScreenMargin),
                ) {
                    item(key = "overview") {
                        Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField)) {
                            MessageDetailsContentCard(contentText, attachmentLabels)
                            MessageFactsSection(record, status, mine, senderNpub, onCopy)
                            if (reactions.isNotEmpty()) MessageReactionsSection(reactions)
                            if (reports != null) {
                                MessageReportsSection(reports, reporterName, canDismissReports, onDismissReport)
                            }
                            if (!mine) {
                                MessageSenderCard(
                                    displayName = senderDisplayName,
                                    seed = record.sender,
                                    avatarUrl = senderAvatarUrl,
                                    allowRemoteAvatarFetch = allowSenderRemoteAvatarFetch,
                                )
                            }
                        }
                    }
                    if (mine) messageRecipientItems(recipients, status)
                }
            }
        }
    }
}

/** A card with its section header above it, on the card's own content line. */
@Composable
private fun MessageCardGroup(
    title: String,
    content: @Composable () -> Unit,
) {
    Column {
        SectionHeader(
            text = title,
            contentPadding =
                PaddingValues(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = WhiteNoiseSpacing.Related,
                ),
        )
        content()
    }
}

/** The message on its own card: text and attachment names. */
@Composable
private fun MessageDetailsContentCard(
    text: AnnotatedString,
    attachmentLabels: List<String>,
) {
    if (text.text.isBlank() && attachmentLabels.isEmpty()) return
    Surface(
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            if (text.text.isNotBlank()) {
                MarkdownTimestampText(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            attachmentLabels.forEach { label ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_description),
                        contentDescription = null,
                        modifier = Modifier.size(AttachmentGlyphSize),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** Status, the relevant time, the sender's own time when it differs, expiry, ids with copy actions. */
@Composable
private fun MessageFactsSection(
    record: AppMessageRecordFfi,
    status: MessageStatus,
    mine: Boolean,
    senderNpub: String,
    onCopy: (String) -> Unit,
) {
    val configuration = LocalConfiguration.current
    val locale = remember(configuration) { ConfigurationCompat.getLocales(configuration)[0] ?: Locale.ROOT }
    val zone = remember { ZoneId.systemDefault() }
    val display = currentDateTimeDisplay()
    val statusText = labelFor(status, messageStatusLabels())
    val timeLabel =
        when (status) {
            MessageStatus.Sent -> R.string.message_info_sent_at
            MessageStatus.Received -> R.string.message_info_received_at
            MessageStatus.Pending, MessageStatus.Failed -> R.string.message_info_created_at
        }
    val primarySeconds = if (!mine && record.receivedAt > 0uL) record.receivedAt else record.recordedAt
    val showSenderTime = !mine && shouldShowOriginalTimestamp(record.recordedAt, record.receivedAt)
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(MESSAGE_FACTS_TAG),
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column {
            FactRow(stringResource(R.string.message_info_status), statusText)
            FactRow(stringResource(timeLabel), editHistoryRevisionTime(primarySeconds, locale, zone, display))
            if (showSenderTime) {
                FactRow(
                    stringResource(R.string.message_sender_time),
                    editHistoryRevisionTime(record.recordedAt, locale, zone, display),
                )
            }
            record.retentionExpiresAt?.takeIf { it > 0uL }?.let { expiresAt ->
                FactRow(
                    stringResource(R.string.message_info_disappears_at),
                    editHistoryRevisionTime(expiresAt, locale, zone, display),
                )
            }
            if (record.messageIdHex.isNotBlank()) {
                FactRow(
                    label = stringResource(R.string.message_info_message_id),
                    value = record.messageIdHex,
                    copyLabel = stringResource(R.string.message_copy_id),
                    onCopy = { onCopy(record.messageIdHex) },
                )
            }
            if (!mine && senderNpub.isNotBlank()) {
                FactRow(
                    label = stringResource(R.string.message_sender_public_key),
                    value = senderNpub,
                    copyLabel = stringResource(R.string.message_copy_sender_key),
                    onCopy = { onCopy(senderNpub) },
                )
            }
        }
    }
}

/** Localized labels for each delivery status. */
@Composable
private fun messageStatusLabels(): MessageStatusLabels =
    MessageStatusLabels(
        pending = stringResource(R.string.message_status_pending),
        sent = stringResource(R.string.message_status_sent),
        received = stringResource(R.string.message_status_received),
        failed = stringResource(R.string.message_status_failed),
    )

/** One label / value row of the facts table, with an optional copy action. */
@Composable
private fun FactRow(
    label: String,
    value: String,
    copyLabel: String? = null,
    onCopy: (() -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = {
            Text(
                value,
                maxLines = if (onCopy == null) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent =
            if (onCopy == null) {
                null
            } else {
                {
                    IconButton(onClick = onCopy) {
                        Icon(painterResource(R.drawable.ic_content_copy), contentDescription = copyLabel)
                    }
                }
            },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** Reactions with their counts. */
@Composable
private fun MessageReactionsSection(reactions: List<ReactionTally>) {
    MessageCardGroup(stringResource(R.string.reactions)) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            border = amoledOutlineBorder(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column {
                reactions.forEachIndexed { index, tally ->
                    if (index > 0) {
                        AppDivider(
                            modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                        )
                    }
                    ListItem(
                        modifier = Modifier.testTag("message.details.reaction.$index"),
                        headlineContent = {
                            Text(pluralStringResource(R.plurals.people_reacted, tally.count, tally.count))
                        },
                        leadingContent = {
                            EmojiLabel(tally.emoji, style = LocalTextStyle.current.copy(fontSize = ReactionGlyphSize))
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
    }
}

/**
 * Reports members filed against this message, newest first with dismissed ones last. Each names its reason,
 * the reporter and the time; an admin can dismiss an open one, which MarmotKit shares with the other admins.
 */
@Composable
private fun MessageReportsSection(
    reports: List<ContentReportFfi>,
    reporterName: (String) -> String,
    canDismiss: Boolean,
    onDismiss: (ContentReportFfi) -> Unit,
) {
    MessageCardGroup(stringResource(R.string.message_reports_section)) {
        val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.ROOT
        val zone = ZoneId.systemDefault()
        Surface(
            modifier = Modifier.fillMaxWidth().testTag("message.details.reports"),
            border = amoledOutlineBorder(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Column {
                reports.forEachIndexed { index, report ->
                    if (index > 0) {
                        AppDivider(
                            modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                        )
                    }
                    MessageReportRow(report, index, reporterName(report.reporter), locale, zone, canDismiss, onDismiss)
                }
            }
        }
    }
}

/** One report: its reason, the reporter's explanation and name, when it was filed, and its dismissal state. */
@Suppress("LongParameterList")
@Composable
private fun MessageReportRow(
    report: ContentReportFfi,
    index: Int,
    reporter: String,
    locale: Locale,
    zone: ZoneId,
    canDismiss: Boolean,
    onDismiss: (ContentReportFfi) -> Unit,
) {
    val display = currentDateTimeDisplay()
    val filedAt =
        remember(report.reportedAt, locale, zone, display) {
            editHistoryRevisionTime(report.reportedAt, locale, zone, display)
        }
    ListItem(
        modifier = Modifier.testTag("message.details.report.$index"),
        headlineContent = { Text(stringResource(reportReasonLabel(report.reason))) },
        supportingContent = {
            Column {
                if (report.explanation.isNotBlank()) EmojiLabel(report.explanation)
                EmojiLabel(stringResource(R.string.report_reported_by, reporter))
                Text(filedAt, style = MaterialTheme.typography.labelSmall)
            }
        },
        trailingContent = {
            when {
                report.dismissed -> Text(stringResource(R.string.report_dismissed_label))
                canDismiss -> {
                    TextButton(onClick = { onDismiss(report) }) {
                        Text(stringResource(R.string.report_dismiss))
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** Who sent an incoming message. */
@Composable
private fun MessageSenderCard(
    displayName: String,
    seed: String,
    avatarUrl: String?,
    allowRemoteAvatarFetch: Boolean,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.sent_from)) },
            supportingContent = { EmojiLabel(displayName) },
            leadingContent = {
                Avatar(
                    title = displayName,
                    seed = seed,
                    size = DeliveryAvatarSize,
                    pictureUrl = avatarUrl,
                    pictureDomain = AvatarImageLoader.publicProfiles(),
                    followedAccount = seed,
                    allowRemoteFetch = allowRemoteAvatarFetch,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

/** Every recipient of an outgoing message with its delivery state, on one card below the overview. */
private fun LazyListScope.messageRecipientItems(
    recipients: List<MessageDetailsRecipient>,
    status: MessageStatus,
) {
    itemsIndexed(recipients, key = { _, it -> it.key }, contentType = { _, _ -> "recipient" }) { index, recipient ->
        Box(Modifier.padding(top = if (index == 0) WhiteNoiseSpacing.FormField else 0.dp).clipToBounds()) {
            MessageRecipientsCardSlice(first = index == 0, last = index == recipients.lastIndex)
            MessageRecipientRow(recipient, status)
        }
    }
}

/** One recipient's name, picture and delivery state. */
@Composable
private fun MessageRecipientRow(
    delivery: MessageDetailsRecipient,
    status: MessageStatus,
) {
    val recipient = delivery.identity()
    val statusText = labelFor(status, messageStatusLabels())
    ListItem(
        headlineContent = { EmojiLabel(recipient.title) },
        supportingContent = { Text(statusText) },
        leadingContent = {
            Avatar(
                title = recipient.title,
                seed = recipient.seed,
                size = DeliveryAvatarSize,
                pictureUrl = recipient.avatarUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                followedAccount = recipient.seed,
                allowRemoteFetch = recipient.allowRemoteAvatarFetch,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/**
 * Draws one row's part of the card all recipients share. The card runs a row's height past an edge that joins
 * another row, and the clipping parent hides that part, so the corners and outline appear only at the ends.
 */
@Composable
private fun BoxScope.MessageRecipientsCardSlice(
    first: Boolean,
    last: Boolean,
) {
    val shape = MaterialTheme.shapes.large
    val outline = amoledOutlineBorder()
    Box(
        Modifier
            .matchParentSize()
            .layout { measurable, constraints ->
                val row = constraints.maxHeight
                val above = if (first) 0 else row
                val below = if (last) 0 else row
                val card = measurable.measure(Constraints.fixed(constraints.maxWidth, above + row + below))
                layout(constraints.maxWidth, row) { card.place(0, -above) }
            }.then(if (outline != null) Modifier.border(outline, shape) else Modifier)
            .background(MaterialTheme.colorScheme.surfaceContainerLow, shape),
    )
}

private val AttachmentGlyphSize = 20.dp
private val DeliveryAvatarSize = WhiteNoiseSizes.AvatarCompact
private val ReactionGlyphSize = 24.sp
