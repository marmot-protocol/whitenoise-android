package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.text.BidiFormatter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.GroupInvitePlanCard
import dev.ipf.whitenoise.android.state.GroupInvitePlanPhase
import dev.ipf.whitenoise.android.state.GroupInvitePlans
import dev.ipf.whitenoise.android.state.GroupInvitePlansPresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.changesInvitePlans
import dev.ipf.whitenoise.android.state.planMemberKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.subscribeEventsOwned
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val INVITE_PLAN_SUBSCRIPTION_RETRY_MS = 2_000L
private const val INVITE_PLAN_ACTIVE_POLL_MS = 5_000L

/**
 * Binds the controller's shared invite-plan holder to this composition. While started it reads once, re-reads on this
 * group's state and invitation delivery events, and polls every five seconds only while a plan is active, all in one
 * lifecycle scope. Only one binding observes at a time: a member profile above Members shares the same holder and
 * waits its turn.
 * While the controller's account is not the active one or is being torn down, it returns nothing and opens nothing.
 */
@Composable
internal fun rememberGroupInvitePlans(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): GroupInvitePlans? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Fenced during composition as well as before publication, so a filled holder never renders for a stale account.
    val owned = controller.invitePlans?.takeIf { it.owns() }
    LaunchedEffect(owned, lifecycle) {
        val owner = owned ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            owner.runExclusiveObserver {
                coroutineScope {
                    // Held, retried or failed batches raise no event of their own, so an active plan is also re-read.
                    val poller = launch { owner.pollWhileActive(INVITE_PLAN_ACTIVE_POLL_MS) }
                    val expirer = launch { owner.expireFinishedCards() }
                    try {
                        while (owner.owns()) {
                            val observed =
                                withContext(Dispatchers.IO) {
                                    runCatchingCancellable {
                                        appState.subscribeEventsOwned().use { live ->
                                            owner.observe({ live.next() }) { event ->
                                                event.changesInvitePlans(owner.accountRef, owner.groupIdHex)
                                            }
                                        }
                                        true
                                    }.getOrDefault(false)
                                }
                            if (!observed) owner.refresh()
                            delay(INVITE_PLAN_SUBSCRIPTION_RETRY_MS)
                        }
                    } finally {
                        poller.cancel()
                        expirer.cancel()
                    }
                }
            }
        }
    }
    return owned
}

/**
 * The group's two invitation trackers the details routes share: per-person Welcome [deliveries] and MDK's durable
 * invite [plans]. Both are null for a direct message.
 */
@Stable
internal class GroupInviteTracking(
    val deliveries: GroupInviteDeliveries?,
    val plans: GroupInvitePlans?,
)

/** Binds both invitation trackers for [controller]'s group, or neither for a direct message. */
@Composable
internal fun rememberGroupInviteTracking(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    isDm: Boolean,
): GroupInviteTracking {
    val deliveries = if (isDm) null else rememberGroupInviteDeliveries(appState, controller)
    val plans = if (isDm) null else rememberGroupInvitePlans(appState, controller)
    return remember(deliveries, plans) { GroupInviteTracking(deliveries, plans) }
}

/**
 * How many people the group still waits on: pending invitations and queued deliveries, plus anyone an active plan
 * has yet to add, each counted once and never someone already on the roster.
 */
internal fun groupPendingInviteCount(
    controller: ConversationController,
    invites: GroupInviteTracking,
): Int {
    val pending = groupPendingInvites(controller, invites.deliveries).mapTo(HashSet()) { planMemberKey(it.memberRef) }
    val roster = controller.members.mapTo(HashSet()) { planMemberKey(it.memberIdHex) }
    val planned =
        invites.plans
            ?.presentation
            ?.activeInviteeIds
            .orEmpty()
            .filterNot { it in roster || it in pending }
    return pending.size + planned.size
}

/** The plan cards of [plans], or nothing while it has none to show. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupInvitePlanCards(
    plans: GroupInvitePlans?,
    onCopy: (String) -> Unit,
) {
    val holder = plans ?: return
    GroupInvitePlanCardList(holder.presentation, onDismiss = holder::dismissFinished, onCopy = onCopy)
}

/**
 * Stacks one card per shown plan above the roster. Active plans show progress and why they wait; finished plans list
 * who could not be added and offer Dismiss per card. No card offers cancel or retry, or shows a plan or commit id.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupInvitePlanCardList(
    presentation: GroupInvitePlansPresentation,
    onDismiss: (planId: String, updatedAtMs: Long) -> Unit,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (presentation.cards.isEmpty()) return
    Column(
        modifier =
            modifier.padding(
                horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                vertical = WhiteNoiseSpacing.NoticeVerticalInset,
            ),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        presentation.cards.forEachIndexed { index, card ->
            GroupInvitePlanCardView(index, card, onDismiss, onCopy)
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun GroupInvitePlanCardView(
    index: Int,
    card: GroupInvitePlanCard,
    onDismiss: (planId: String, updatedAtMs: Long) -> Unit,
    onCopy: (String) -> Unit,
) {
    val summary = invitePlanSummary(card)
    WhiteNoiseCallout(
        modifier = Modifier.testTag("group-invite-plan.card.$index"),
        title = stringResource(card.phase.titleRes()),
        icon = card.phase.iconRes(),
        trailing =
            if (card.phase.active) {
                null
            } else {
                {
                    IconButton(
                        onClick = { onDismiss(card.planId, card.updatedAtMs) },
                        modifier = Modifier.testTag("group-invite-plan.dismiss.$index"),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.dismiss),
                        )
                    }
                }
            },
    ) {
        Text(
            summary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        card.phase.waitDetailRes()?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
        if (card.phase == GroupInvitePlanPhase.ADDING) {
            val progressModifier = Modifier.fillMaxWidth().testTag("group-invite-plan.progress.$index")
            if (card.addedCount > 0 && card.totalCount > 0) {
                val fraction = card.addedCount.toFloat() / card.totalCount
                LinearProgressIndicator(progress = { fraction }, modifier = progressModifier)
            } else {
                LinearProgressIndicator(modifier = progressModifier)
            }
        }
        InvitePlanFailureLines(index, card, onCopy)
    }
}

/** Who a plan could not add: one group-wide line, or each named person with a reason and a count for the rest. */
@Suppress("FunctionNaming")
@Composable
private fun InvitePlanFailureLines(
    index: Int,
    card: GroupInvitePlanCard,
    onCopy: (String) -> Unit,
) {
    card.groupWideFailureRes?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val bidi = remember(rtl) { BidiFormatter.Builder(rtl).build() }
    val fallbackLabel = stringResource(R.string.someone)
    card.failures.forEach { line ->
        val display = line.label.ifBlank { fallbackLabel }
        Text(stringResource(line.reasonRes, bidi.unicodeWrap(display)), style = MaterialTheme.typography.bodyMedium)
    }
    if (card.hiddenFailureCount > 0) {
        Text(
            pluralStringResource(
                R.plurals.group_invite_plan_more_failures,
                card.hiddenFailureCount,
                card.hiddenFailureCount,
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (card.hasMissingInboxRoute || card.failures.any { it.copiesInboxInstructions }) {
        val instructions = stringResource(R.string.group_invite_inbox_instructions_no_inbox_terminal)
        TextButton(
            onClick = { onCopy(instructions) },
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
            modifier = Modifier.testTag("group-invite-plan.copy-inbox.$index"),
        ) {
            Icon(
                painterResource(R.drawable.ic_content_copy),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.new_message_copy_inbox_instructions))
        }
    }
}

/** The card's count line: added of total, then what remains while active, then who could not be added. */
@Composable
private fun invitePlanSummary(card: GroupInvitePlanCard): String {
    val parts =
        buildList {
            add(
                pluralStringResource(
                    R.plurals.group_invite_plan_added,
                    card.totalCount,
                    card.addedCount,
                    card.totalCount,
                ),
            )
            if (card.phase.active && card.remainingCount > 0) {
                add(
                    pluralStringResource(
                        R.plurals.group_invite_plan_remaining,
                        card.remainingCount,
                        card.remainingCount,
                    ),
                )
            }
            if (card.failedCount > 0) {
                add(pluralStringResource(R.plurals.group_invite_plan_not_added, card.failedCount, card.failedCount))
            }
        }
    val join = stringResource(R.string.group_invite_plan_summary_join)
    return parts.reduce { first, next -> join.format(Locale.ROOT, first, next) }
}

@StringRes
private fun GroupInvitePlanPhase.titleRes(): Int =
    when (this) {
        GroupInvitePlanPhase.ADDING -> R.string.group_invite_plan_title_active
        GroupInvitePlanPhase.PAUSED_UNDELIVERED,
        GroupInvitePlanPhase.PAUSED_CATCHING_UP,
        -> R.string.group_invite_plan_title_paused
        GroupInvitePlanPhase.QUEUED -> R.string.group_invite_plan_title_queued
        GroupInvitePlanPhase.PARTIAL_FAILURE -> R.string.group_invite_plan_title_partial_failure
        GroupInvitePlanPhase.FAILED -> R.string.group_invite_plan_title_failed
    }

@DrawableRes
private fun GroupInvitePlanPhase.iconRes(): Int =
    when (this) {
        GroupInvitePlanPhase.ADDING -> R.drawable.ic_group_add
        GroupInvitePlanPhase.PAUSED_UNDELIVERED,
        GroupInvitePlanPhase.PAUSED_CATCHING_UP,
        GroupInvitePlanPhase.QUEUED,
        -> R.drawable.ic_schedule
        GroupInvitePlanPhase.PARTIAL_FAILURE,
        GroupInvitePlanPhase.FAILED,
        -> R.drawable.ic_warning
    }

/** Why a waiting plan waits, or null when it is adding or finished. */
@StringRes
private fun GroupInvitePlanPhase.waitDetailRes(): Int? =
    when (this) {
        GroupInvitePlanPhase.PAUSED_UNDELIVERED -> R.string.group_invite_plan_hold_undelivered
        GroupInvitePlanPhase.PAUSED_CATCHING_UP -> R.string.group_invite_plan_hold_catching_up
        GroupInvitePlanPhase.QUEUED -> R.string.group_invite_plan_queued_detail
        GroupInvitePlanPhase.ADDING,
        GroupInvitePlanPhase.PARTIAL_FAILURE,
        GroupInvitePlanPhase.FAILED,
        -> null
    }
