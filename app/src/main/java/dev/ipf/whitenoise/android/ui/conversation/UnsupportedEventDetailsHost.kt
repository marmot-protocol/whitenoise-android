@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.UnsupportedEventSummary
import dev.ipf.whitenoise.android.core.formatUnsupportedEventDetailsForCopy
import dev.ipf.whitenoise.android.core.summarizeUnsupportedEvent
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.RetainedRowWatch
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.design.KeyboardPreservingBottomSheet
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.delay

internal const val UNSUPPORTED_EVENT_DETAILS_SHEET_TAG = "unsupported-event-details-sheet"
internal const val UNSUPPORTED_EVENT_DETAILS_CONTENT_TAG = "unsupported-event-details-content"
internal const val UNSUPPORTED_EVENT_DETAILS_TAGS_TAG = "unsupported-event-details-tags"
internal const val UNSUPPORTED_EVENT_COPY_DETAILS_TAG = "unsupported-event-copy-details"

private val DETAILS_LIST_MAX_HEIGHT = 420.dp

/** The unsupported event currently open for inspection, bound to its exact account, chat, and row. */
internal data class OpenUnsupportedEventDetails(
    val owner: UnsupportedEventOwner,
    val item: TimelineMessage,
)

/**
 * Conversation-level state for the unsupported-event details sheet, surviving lazy-list recycling
 * while dismissing automatically if the row expires, is deleted, or the account/chat changes (#5158).
 */
internal class UnsupportedEventDetailsHostState {
    var open: OpenUnsupportedEventDetails? by mutableStateOf(null)
        private set

    fun show(
        owner: UnsupportedEventOwner,
        item: TimelineMessage,
    ) {
        open = OpenUnsupportedEventDetails(owner, item)
    }

    fun dismissIf(owner: UnsupportedEventOwner) {
        if (open?.owner == owner) open = null
    }

    fun dismiss() {
        open = null
    }
}

internal val LocalUnsupportedEventDetailsHost = compositionLocalOf<UnsupportedEventDetailsHostState?> { null }

/** Provides and mounts the conversation-scoped unsupported-event details host around [content]. */
@Composable
internal fun ProvideUnsupportedEventDetailsHost(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    content: @Composable () -> Unit,
) {
    val host = remember(controller, accountRef) { UnsupportedEventDetailsHostState() }
    CompositionLocalProvider(LocalUnsupportedEventDetailsHost provides host) {
        UnsupportedEventDetailsHost(host, controller, appState)
        content()
    }
}

/** Hosts the unsupported-event details sheet and dismisses it whenever the row expires or is deleted. */
@Composable
internal fun UnsupportedEventDetailsHost(
    host: UnsupportedEventDetailsHostState,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onDismissed: () -> Unit = {},
) {
    val open = host.open ?: return
    val liveItem = controller.retainedTimelineItem(open.owner.messageIdHex)
    val gone =
        isUnsupportedEventUnavailable(
            owner = open.owner,
            liveItem = liveItem,
            controller = controller,
            appState = appState,
        )
    val closeSheet: () -> Unit = {
        host.dismissIf(open.owner)
        onDismissed()
    }
    val rememberedDeadline = remember(open.owner) { arrayOfNulls<Long>(1) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(
        lifecycle,
        open.owner,
        gone,
        liveItem == null,
        controller.timeline,
        controller.deletedMessageIds,
        controller.lastReadMessageId,
        controller.readAnchorRevision,
    ) {
        if (gone) {
            closeSheet()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val expired =
                liveItem == null ||
                    controller.awaitUnsupportedEventExpiry(open.owner.messageIdHex, rememberedDeadline)
            if (expired) {
                closeSheet()
            }
        }
    }
    if (gone || liveItem == null) return

    val summary = remember(liveItem.record) { summarizeUnsupportedEvent(liveItem.record) }
    val senderName =
        appState
            .contactDisplayNameCachedOrNull(open.owner.accountRef, liveItem.record.sender)
            ?.takeIf { it.isNotBlank() }
            ?: remember(liveItem.record.sender) { IdentityFormatter.short(liveItem.record.sender) }
    UnsupportedEventDetailsSheet(
        summary = summary,
        eventIdHex = liveItem.record.messageIdHex,
        senderName = senderName,
        onDismissRequest = closeSheet,
    )
}

/** Inert plain-text details sheet showing kind, sender, ID, bounded content, and bounded tags. */
@Composable
internal fun UnsupportedEventDetailsSheet(
    summary: UnsupportedEventSummary,
    eventIdHex: String,
    senderName: String,
    onDismissRequest: () -> Unit,
) {
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.unsupported_event_copy_details)
    KeyboardPreservingBottomSheet(
        paneTitle = stringResource(R.string.unsupported_event_details_title),
        onDismissRequest = onDismissRequest,
        modifier = Modifier.testTag(UNSUPPORTED_EVENT_DETAILS_SHEET_TAG),
    ) {
        UnsupportedEventDetailsBody(
            summary = summary,
            eventIdHex = eventIdHex,
            senderName = senderName,
            onCopy = {
                val payload = formatUnsupportedEventDetailsForCopy(summary, eventIdHex, senderName)
                clipboard.copy(payload, copyLabel)
            },
            onClose = onDismissRequest,
        )
    }
}

/** Pure sheet content for unsupported event details, also directly renderable in screenshot tests. */
@Composable
internal fun UnsupportedEventDetailsBody(
    summary: UnsupportedEventSummary,
    eventIdHex: String,
    senderName: String,
    onCopy: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
    ) {
        Text(
            text = stringResource(R.string.unsupported_event_details_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.unsupported_event_details_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = DETAILS_LIST_MAX_HEIGHT),
            contentPadding = PaddingValues(vertical = Dimens.spaceXs),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        ) {
            unsupportedEventDetailsItems(summary, eventIdHex, senderName)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = onCopy,
                modifier = Modifier.testTag(UNSUPPORTED_EVENT_COPY_DETAILS_TAG),
            ) {
                Text(stringResource(R.string.unsupported_event_copy_details))
            }
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

private fun LazyListScope.unsupportedEventDetailsItems(
    summary: UnsupportedEventSummary,
    eventIdHex: String,
    senderName: String,
) {
    item("meta-kind") {
        UnsupportedEventField(
            label = stringResource(R.string.unsupported_event_field_kind),
            value = stringResource(R.string.unsupported_event_kind, summary.kind.toLong()),
            monospace = true,
        )
    }
    item("meta-sender") {
        UnsupportedEventField(
            label = stringResource(R.string.unsupported_event_field_sender),
            value = senderName,
            monospace = false,
        )
    }
    if (eventIdHex.isNotBlank()) {
        item("meta-id") {
            UnsupportedEventField(
                label = stringResource(R.string.unsupported_event_field_id),
                value = eventIdHex,
                monospace = true,
            )
        }
    }
    item("content-section") {
        UnsupportedEventContentField(summary)
    }
    if (summary.tags.isNotEmpty()) {
        item("tags-heading") {
            Text(
                text = stringResource(R.string.unsupported_event_field_tags),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(UNSUPPORTED_EVENT_DETAILS_TAGS_TAG).semantics { heading() },
            )
        }
        itemsIndexed(summary.tags, key = { index, tag -> "tag:$index:${tag.name}" }) { _, tag ->
            val rendered = if (tag.value.isNotEmpty()) "${tag.name}: ${tag.value}" else tag.name
            Text(
                text = rendered,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (summary.omittedTagCount > 0) {
            item("tags-omitted") {
                Text(
                    text = stringResource(R.string.unsupported_event_tags_omitted, summary.omittedTagCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun UnsupportedEventContentField(summary: UnsupportedEventSummary) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Text(
            text = stringResource(R.string.unsupported_event_field_content),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = summary.detailsContent ?: stringResource(R.string.unsupported_event_empty_content),
            style = MaterialTheme.typography.bodyMedium,
            color =
                if (summary.detailsContent != null) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            modifier = Modifier.testTag(UNSUPPORTED_EVENT_DETAILS_CONTENT_TAG),
        )
        if (summary.detailsContentTruncated) {
            Text(
                text = stringResource(R.string.unsupported_event_content_truncated),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UnsupportedEventField(
    label: String,
    value: String,
    monospace: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun isUnsupportedEventUnavailable(
    owner: UnsupportedEventOwner,
    liveItem: TimelineMessage?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): Boolean {
    val ownerValid =
        !appState.appLock.screenVisible &&
            controller.acceptsConversationActionOwner(owner.accountRef, owner.groupIdHex)
    val deleted =
        MessageProjector.isDeleted(owner.messageIdHex, controller.deletedMessageIds) ||
            liveItem?.projected?.deleted == true
    val invalidated = liveItem?.projected?.invalidationStatus != null
    val expired = controller.isRetainedRowGone(owner.messageIdHex)
    return !ownerValid || deleted || invalidated || expired
}

private suspend fun ConversationController.awaitUnsupportedEventExpiry(
    messageId: String,
    remembered: Array<Long?>,
): Boolean {
    while (true) {
        when (val watch = watchRetainedRow(messageId, remembered[0])) {
            RetainedRowWatch.Gone -> return true
            RetainedRowWatch.Unwatched -> return false
            is RetainedRowWatch.Waiting -> {
                remembered[0] = watch.deadlineMillis
                delay(watch.delayMillis)
            }
        }
    }
}
