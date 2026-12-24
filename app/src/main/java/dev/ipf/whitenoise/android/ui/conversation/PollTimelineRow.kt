package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PollVoteIntent
import dev.ipf.whitenoise.android.state.PollVoteQueue
import dev.ipf.whitenoise.android.state.PollVoteStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.retainedPollVotes
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedCard
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedPadding
import dev.ipf.whitenoise.android.ui.theme.Radii
import kotlinx.coroutines.delay
import java.time.format.FormatStyle

private const val POLL_MILLIS_PER_SECOND = 1_000L
private const val POLL_PENDING_DELAY_MILLIS = 300L
internal const val POLL_VIEW_VOTES_TAG = "poll-view-votes"

/** Poll content inside the ordinary message action/gesture surface; voting has its own deadline. */
@Composable
@Suppress("FunctionNaming")
internal fun PollMessageContent(
    item: TimelineMessage,
    controller: ConversationController,
    canVote: Boolean,
    modifier: Modifier = Modifier,
    footer: (@Composable () -> Unit)? = null,
) {
    val poll = item.projected?.poll ?: return
    val owner =
        remember(controller, item.record.messageIdHex) {
            PollMessageActionOwner(controller.boundAccountRef, controller.group.groupIdHex, item.record.messageIdHex)
        }
    var queue by remember(controller, owner) { mutableStateOf(controller.retainedPollVotes()[owner.messageId]) }
    // A vote can outlast this conversation's owner, so a settled one rechecks it before the card accepts more taps.
    val ownerAvailable =
        queue?.draining != false || controller.acceptsConversationActionOwner(owner.accountRef, owner.groupId)
    val votesHost = LocalPollVotesHost.current
    // The conversation screen hosts the votes sheet, so it outlives this row when the list disposes it.
    LaunchedEffect(votesHost, owner, poll) { votesHost?.update(owner, poll) }
    var deadlineReached by remember(owner, poll.endsAt) {
        mutableStateOf(pollDeadlineReached(poll.endsAt, System.currentTimeMillis()))
    }
    LaunchedEffect(owner, poll.endsAt) {
        val deadline =
            poll.endsAt
                ?.toLong()
                ?.plus(1L)
                ?.times(POLL_MILLIS_PER_SECOND) ?: return@LaunchedEffect
        val remaining = deadline - System.currentTimeMillis()
        if (remaining > 0L) delay(remaining)
        deadlineReached = true
    }
    Box(modifier.fillMaxWidth()) {
        key(owner) {
            PollVotingCard(
                poll = poll,
                voteKey = owner.accountRef to owner.messageId,
                canVote = canVote && ownerAvailable && !deadlineReached,
                open = poll.open && !deadlineReached,
                footer = footer,
                onViewVotes = votesHost?.let { host -> { host.show(owner, poll) } },
                onVote = { optionId -> queue = submitOwnedPollVote(controller, owner, optionId, queue) },
                queue = queue,
            )
        }
    }
}

/** Previews selections immediately and provides feedback for a slow withdrawal or a failed vote. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun PollVotingCard(
    poll: PollProjectionFfi,
    voteKey: Pair<String?, String>,
    canVote: Boolean,
    onVote: (String?) -> Unit,
    queue: PollVoteQueue? = null,
    open: Boolean = poll.open,
    footer: (@Composable () -> Unit)? = null,
    onViewVotes: (() -> Unit)? = null,
) {
    val draining = queue?.draining == true
    val effectiveCanVote = canVote && open
    val pending = queue?.shownIntent(poll.localSelection)?.takeIf { effectiveCanVote }
    LaunchedEffect(queue, draining, pending, poll.localSelection, effectiveCanVote) {
        queue?.reconcile(poll.localSelection, effectiveCanVote)
    }
    val displayedPoll = pending?.let { optimisticPollProjection(poll, it.selection) } ?: poll
    val status = queue?.status?.takeIf { effectiveCanVote } ?: PollVoteStatus.IDLE
    val submitting = status == PollVoteStatus.SUBMITTING

    PollCard(
        poll = displayedPoll,
        canVote = effectiveCanVote,
        open = open,
        status = status,
        pendingOptions = rememberDelayedPollProgress(voteKey, pending, submitting),
        withdrawalPending = submitting && pending?.selection?.isEmpty() == true,
        footer = footer,
        onViewVotes = onViewVotes,
        onVote = onVote,
        onWithdraw = { onVote(null) },
    )
}

/** Delays pending feedback and resets the delay for a different owner or submission. */
@Composable
private fun rememberDelayedPollProgress(
    voteKey: Pair<String?, String>,
    intent: PollVoteIntent?,
    submitting: Boolean,
): Set<String> {
    var showProgress by remember(voteKey, intent, submitting) { mutableStateOf(false) }
    LaunchedEffect(voteKey, intent, submitting) {
        if (submitting) {
            delay(POLL_PENDING_DELAY_MILLIS)
            showProgress = true
        }
    }
    return if (showProgress) intent?.affectedOptions.orEmpty() else emptySet()
}

/** Renders the projected question, live tally, local selection, and closed state. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun PollCard(
    poll: PollProjectionFfi,
    canVote: Boolean,
    onVote: (String) -> Unit,
    open: Boolean = poll.open,
    status: PollVoteStatus = PollVoteStatus.IDLE,
    footer: (@Composable () -> Unit)? = null,
    onViewVotes: (() -> Unit)? = null,
    onWithdraw: (() -> Unit)? = null,
    pendingOptions: Set<String> = emptySet(),
    withdrawalPending: Boolean = false,
) {
    val locale = LocalConfiguration.current.locales[0]
    val display = currentDateTimeDisplay()
    ConversationEmbedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(ConversationEmbedPadding),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EmojiLabel(
                poll.question,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
            )
            Text(
                stringResource(
                    if (poll.pollType == PollTypeFfi.SINGLE_CHOICE) {
                        R.string.poll_single_choice
                    } else {
                        R.string.poll_multiple_choice
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            poll.options.forEach { option ->
                PollOptionRow(
                    option,
                    selected = option.id in poll.localSelection,
                    fraction = pollResultFraction(option.votes, poll.participants),
                    canVote = canVote,
                    pending = option.id in pendingOptions,
                    onVote = onVote,
                )
            }
            PollParticipantsRow(
                poll.participants,
                onViewVotes,
                onWithdraw.takeIf { open && (poll.localSelection.isNotEmpty() || withdrawalPending) },
                canWithdraw = canVote && poll.localSelection.isNotEmpty(),
                showWithdrawalProgress = withdrawalPending && pendingOptions.isNotEmpty(),
            )
            val endsAt = poll.endsAt
            if (open && endsAt != null) {
                val deadline =
                    remember(endsAt, locale, display) {
                        IdentityFormatter.dateTime(endsAt, locale, display = display, dateStyle = FormatStyle.SHORT)
                    }
                Text(stringResource(R.string.poll_ends_at, deadline), style = MaterialTheme.typography.labelSmall)
            }
            PollVoteStatusLabel(status)
            if (!open) Text(stringResource(R.string.poll_closed), style = MaterialTheme.typography.labelMedium)
            footer?.let { content ->
                Box(Modifier.align(Alignment.End)) { content() }
            }
        }
    }
}

/** Groups the participant count and poll actions, wrapping when the labels need more space. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
private fun PollParticipantsRow(
    participants: ULong,
    onViewVotes: (() -> Unit)?,
    onWithdraw: (() -> Unit)?,
    canWithdraw: Boolean,
    showWithdrawalProgress: Boolean,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val count = participants.toInt()
        Text(
            pluralStringResource(R.plurals.poll_participants, count, count),
            style = MaterialTheme.typography.labelSmall,
        )
        if (onViewVotes != null && participants > 0uL) {
            TextButton(onClick = onViewVotes, modifier = Modifier.testTag(POLL_VIEW_VOTES_TAG)) {
                Text(stringResource(R.string.poll_view_votes), style = MaterialTheme.typography.labelMedium)
            }
        }
        if (onWithdraw != null) {
            TextButton(onClick = onWithdraw, enabled = canWithdraw) {
                if (showWithdrawalProgress) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        trackColor = MaterialTheme.colorScheme.outlineVariant,
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(stringResource(R.string.poll_withdraw_vote), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Keeps failed and unconfirmed outcomes visible beneath the poll. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
private fun PollVoteStatusLabel(status: PollVoteStatus) {
    val label =
        when (status) {
            PollVoteStatus.IDLE, PollVoteStatus.SUBMITTING -> return
            PollVoteStatus.UNCONFIRMED -> R.string.delivery_not_confirmed
            PollVoteStatus.FAILED -> R.string.poll_vote_failed
        }
    Text(
        stringResource(label),
        style = MaterialTheme.typography.labelMedium,
        color =
            if (status == PollVoteStatus.FAILED) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
    )
}

/** Keeps vote counts readable in both live and closed polls while retaining a clear tap target. */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
private fun PollOptionRow(
    option: PollOptionResultFfi,
    selected: Boolean,
    fraction: Float,
    canVote: Boolean,
    pending: Boolean,
    onVote: (String) -> Unit,
) {
    val shape = RoundedCornerShape(Radii.xl)
    val pendingDescription = if (pending) stringResource(R.string.sending) else null
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(shape)
                .border(
                    BorderStroke(
                        if (selected) 2.dp else 1.dp,
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    shape,
                ).clickable(enabled = canVote, role = Role.Button) { onVote(option.id) }
                .semantics {
                    this.selected = selected
                    if (pendingDescription != null) stateDescription = pendingDescription
                }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            EmojiLabel(
                (if (selected) "✓  " else "") + option.label,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Content),
            )
            Text(
                pluralStringResource(R.plurals.poll_option_votes, option.votes.toInt(), option.votes.toInt()),
                style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
            )
        }
        Box(
            Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
        ) {
            Surface(Modifier.fillMaxWidth().height(4.dp), color = MaterialTheme.colorScheme.outlineVariant) {}
            Surface(Modifier.fillMaxWidth(fraction).height(4.dp), color = MaterialTheme.colorScheme.primary) {}
        }
    }
}
