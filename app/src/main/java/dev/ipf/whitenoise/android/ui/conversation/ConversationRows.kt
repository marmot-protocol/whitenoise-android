package dev.ipf.whitenoise.android.ui.conversation

import android.text.format.DateUtils
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DateFormatPreference
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.chatHistoryTransfer
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.group.disappearingMessagesLabel
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

internal const val UNREAD_MESSAGES_DIVIDER_CONTENT_TAG = "unread-messages-divider-content"

/** Actual entry-unread count beneath the prototype outline, with native slot spacing accounted for. */
@Composable
internal fun UnreadMessagesDivider(
    count: Int,
    followsDayHeader: Boolean = false,
    followsGroupEvent: Boolean = false,
) {
    val text = pluralStringResource(R.plurals.unread_messages_count, count, count)
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                // Prototype has separate 2dp slots around its 24/16dp divider insets (26/18dp total).
                // Native rows contribute 8dp before this embedded divider and no slot after it.
                .padding(top = if (followsDayHeader || followsGroupEvent) 24.dp else 18.dp, bottom = 18.dp),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag(UNREAD_MESSAGES_DIVIDER_CONTENT_TAG)
                    // A heading, like the day separators, so heading navigation lands on the first unread.
                    .semantics(mergeDescendants = true) { heading() },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            AppDivider(color = MaterialTheme.colorScheme.outline)
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal fun differentDay(
    a: ULong,
    b: ULong,
): Boolean {
    // Received stamps are untrusted; an unrepresentable one is its own "unknown" day.
    val zone = ZoneId.systemDefault()
    return IdentityFormatter.localDate(a, zone) != IdentityFormatter.localDate(b, zone)
}

// Today/Yesterday, then weekday within a week, then a locale-medium date (or the
// user's numeric date format, #3602) — all sourced from the platform so the
// ribbon needs no new translation keys.
internal fun messageDayLabel(
    epochSeconds: ULong,
    locale: Locale,
    dateFormat: DateFormatPreference = DateFormatPreference.Automatic,
): String {
    val zone = ZoneId.systemDefault()
    // Zero and stamps past 9999-12-31T23:59:59Z are unknown; the bound keeps the millisecond product in range.
    val date = epochSeconds.takeIf { it != 0uL }?.let { IdentityFormatter.localDate(it, zone) } ?: return ""
    val days = ChronoUnit.DAYS.between(date, LocalDate.now(zone))
    return when {
        days <= 0L || days == 1L ->
            IdentityFormatter
                .epochMillis(epochSeconds)
                ?.let { millis ->
                    DateUtils
                        .getRelativeTimeSpanString(
                            millis,
                            System.currentTimeMillis(),
                            DateUtils.DAY_IN_MILLIS,
                        ).toString()
                }.orEmpty()
        days in 2L..6L -> date.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, locale)
        else -> IdentityFormatter.date(date, locale, dateFormat, FormatStyle.MEDIUM)
    }
}

/**
 * The day heading above a row recorded at [recordedAt], or null when the row above it, recorded at [olderRecordedAt],
 * is from the same day. A null [olderRecordedAt] means no row is loaded above. The label is relative to today, so it
 * is worked out again after midnight and after a clock or time zone change, not on every scroll or minute.
 */
@Composable
internal fun rememberDaySeparatorLabel(
    olderRecordedAt: ULong?,
    recordedAt: ULong,
    locale: Locale,
): String? {
    val dateFormat = DateTimeFormatState.dateFormat
    return remember(olderRecordedAt, recordedAt, locale, dateFormat, DateTimeFormatState.wallClockRevision) {
        if (olderRecordedAt == null || differentDay(olderRecordedAt, recordedAt)) {
            messageDayLabel(recordedAt, locale, dateFormat)
        } else {
            null
        }
    }
}

/** Localized native date, presented as the prototype's transparent inline heading. */
@Composable
internal fun DaySeparator(
    label: String,
    atTranscriptStart: Boolean = false,
    followsGroupEvent: Boolean = false,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                // A preceding group event already removes the native slot surplus from its bottom inset.
                .padding(
                    top =
                        if (atTranscriptStart) {
                            12.dp
                        } else if (followsGroupEvent) {
                            16.dp
                        } else {
                            10.dp
                        },
                    bottom = 18.dp,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier =
                Modifier
                    .testTag("conversation.date.inline")
                    .background(
                        color = Color.Transparent,
                        shape = CircleShape,
                    ).padding(horizontal = 12.dp, vertical = 3.dp)
                    .semantics { heading() },
        )
    }
}

/**
 * The empty-conversation message, which explains the retention policy when one is in force.
 *
 * The wording never says history was lost: an empty timeline can equally mean nothing was ever sent
 * here (#2674).
 */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationEmptyMessage(
    state: ConversationEmptyState,
    modifier: Modifier = Modifier,
    verticalPadding: Dp = WhiteNoiseSpacing.Section,
) {
    // A chat with nothing local yet says so while its earlier messages are still arriving from another device.
    chatHistoryTransfer(LocalChatHistoryImport.current())?.let { ChatHistoryTransferNotice(it) }
    Box(
        modifier.fillMaxSize().padding(horizontal = WhiteNoiseSpacing.Section, vertical = verticalPadding),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            ConversationEmptyState.NoMessages ->
                Text(
                    stringResource(R.string.no_messages_yet),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            is ConversationEmptyState.DisappearingMessages ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.semantics(mergeDescendants = true) {},
                ) {
                    Text(
                        stringResource(R.string.conversation_empty_disappearing_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(
                            R.string.conversation_empty_disappearing_body,
                            disappearingMessagesLabel(state.retentionSeconds),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
        }
    }
}

/** Offers to add members when the current account is alone in the group. */
@Composable
@Suppress("FunctionNaming")
internal fun EmptyGroupConversation(onAddMembers: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(painterResource(R.drawable.ic_group), contentDescription = null, modifier = Modifier.size(56.dp))
            Text(
                stringResource(R.string.group_empty_only_you_title),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                stringResource(R.string.group_empty_invite_members),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            WhiteNoiseCompactButton(onClick = onAddMembers) {
                Icon(painterResource(R.drawable.ic_add), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.add_member))
            }
        }
    }
}

/**
 * Sticky day-ribbon overlay: the day label of the topmost visible message,
 * faded in only while the timeline is actively scrolling (the inline
 * [DaySeparator]s carry the day at rest).
 *
 * Reads the scroll-backed state (`labelState` derived from
 * `firstVisibleItemIndex`, and `listState.isScrollInProgress`) inside this
 * small child so per-scroll-frame recomposition is confined here and does not
 * propagate to the LazyColumn-hosting Box scope (#375).
 */
@Composable
internal fun BoxScope.StickyDayRibbon(
    listState: androidx.compose.foundation.lazy.LazyListState,
    labelState: State<String>,
) {
    val label by labelState
    val scrollable = listState.canScrollBackward || listState.canScrollForward
    val alpha =
        animateFloatAsState(
            targetValue =
                if (shouldShowStickyDayRibbon(listState.isScrollInProgress, scrollable, label)) {
                    1f
                } else {
                    0f
                },
            label = "stickyDayRibbon",
        )
    // The fade is read while drawing, so its frames redraw the ribbon instead of recomposing it.
    val visible by remember { derivedStateOf { alpha.value > 0.01f } }
    if (visible) {
        PinnedDayRibbonLabel(
            label = label,
            modifier =
                Modifier.align(Alignment.TopCenter).padding(top = WhiteNoiseSpacing.FormField).graphicsLayer {
                    this.alpha = alpha.value
                    clip = true
                },
        )
    }
}

/**
 * The sticky ribbon's label: the day of the oldest row on screen. Native scroll publishes new layout info every
 * frame, so the row's timestamp is derived first and the label is formatted only when that row, the day or the time
 * zone changes.
 */
@Composable
internal fun rememberStickyDayLabelState(
    listState: androidx.compose.foundation.lazy.LazyListState,
    renderedTimeline: List<TimelineMessage>,
    transcriptLocale: Locale,
    trailingRowCount: Int,
): State<String> =
    remember(listState, renderedTimeline, transcriptLocale, trailingRowCount, DateTimeFormatState.wallClockRevision) {
        val oldestVisibleRecordedAt =
            derivedStateOf {
                // Reversed list: the oldest row on screen is the highest visible index.
                val oldestVisibleListIndex =
                    listState.layoutInfo.visibleItemsInfo
                        .lastOrNull()
                        ?.index ?: return@derivedStateOf null
                val i =
                    conversationTimelineIndexForListIndex(
                        listIndex = oldestVisibleListIndex,
                        timelineSize = renderedTimeline.size,
                        trailingRowCount = trailingRowCount,
                    ).coerceIn(0, (renderedTimeline.size - 1).coerceAtLeast(0))
                renderedTimeline.getOrNull(i)?.record?.recordedAt
            }
        derivedStateOf {
            oldestVisibleRecordedAt.value
                ?.let { messageDayLabel(it, transcriptLocale, DateTimeFormatState.dateFormat) }
                .orEmpty()
        }
    }

/** The scrolling date overlay keeps its native visibility owner and the prototype's translucent circular pill. */
@Composable
@Suppress("FunctionNaming")
internal fun PinnedDayRibbonLabel(
    label: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.semantics { heading() },
        border = amoledOutlineBorder(),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceDim.copy(alpha = 0.82f),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
        )
    }
}

internal fun shouldShowStickyDayRibbon(
    isScrollInProgress: Boolean,
    canScrollContent: Boolean,
    label: String,
): Boolean = isScrollInProgress && canScrollContent && label.isNotEmpty()
