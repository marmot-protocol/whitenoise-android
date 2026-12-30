package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.EventsSubscription
import dev.ipf.marmotkit.InviteDeliveryProblemFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.InviteDeliveryNote
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedContactAvatarSource
import dev.ipf.whitenoise.android.state.cachedRosterNameOrNull
import dev.ipf.whitenoise.android.state.cachedRosterTitle
import dev.ipf.whitenoise.android.state.canCancelPendingInvite
import dev.ipf.whitenoise.android.state.defaultPseudonymOrNull
import dev.ipf.whitenoise.android.state.inviteDeliveryNote
import dev.ipf.whitenoise.android.state.pendingInviteLabel
import dev.ipf.whitenoise.android.state.queuedInviteesWithoutRow
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.toRecord
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val INVITE_DELIVERY_SUBSCRIPTION_RETRY_MS = 2_000L
private const val INVITE_DELIVERY_RECONCILE_MS = 30_000L

/**
 * Binds this account's invitation records for the open group to the composition: read on entry and each resume,
 * re-read on this group's delivery events, roster changes and every 30 seconds while started, and released on
 * account, group or runtime change.
 * Direct messages never call it. While the controller's account is not the active one or is being torn down, it
 * returns nothing and opens nothing, even when this composition lingers through an animated account switch.
 */
@Composable
internal fun rememberGroupInviteDeliveries(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): GroupInviteDeliveries? {
    val accountRef = controller.conversationAccountRef
    val groupIdHex = controller.group.groupIdHex
    val runtimeGeneration = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder =
        // The closures capture appState and controller, so a replaced controller must not keep the displaced one's.
        remember(appState, controller, accountRef, groupIdHex, runtimeGeneration) {
            accountRef?.let { account ->
                GroupInviteDeliveries(
                    accountRef = account,
                    groupIdHex = groupIdHex,
                    readDeliveries = {
                        appState.marmotIo { inviteDeliveries(account, groupIdHex) }.map { it.toRecord() }
                    },
                    rosterIds = { controller.members.map { it.memberIdHex } },
                    owns = {
                        appState.activeAccountRef == account &&
                            controller.groupRecovery.ownsGroupRecoveryRead(account, groupIdHex, runtimeGeneration)
                    },
                )
            }
        }
    // Fenced during composition as well as before publication, so a filled holder never renders for a stale account.
    val owned = holder?.takeIf { it.owns() }
    LaunchedEffect(owned, lifecycle) {
        val owner = owned ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // MDK may drop a change event and an event-triggered read may fail with no later event to retry it, so a
            // slow local re-read bounds how long a status can stay stale. It stops with this scope and the ownership.
            launch { owner.reconcile(INVITE_DELIVERY_RECONCILE_MS) }
            // A new subscription opens only while this account, group and runtime still own the screen.
            while (owner.owns()) {
                // Kept inside the IO context: a cancellation after subscribeEvents returns but before that context
                // returns would otherwise drop the native handle unreleased (#3718).
                var subscription: EventsSubscription? = null
                try {
                    runCatchingCancellable { appState.marmotIo { subscription = subscribeEvents() } }
                    val live = subscription
                    if (live == null) {
                        owner.refresh()
                    } else {
                        owner.observe({ withContext(Dispatchers.IO) { live.next() } }) { event ->
                            event is MarmotEventFfi.InviteDeliveryChanged &&
                                event.accountLabel == owner.accountRef &&
                                event.delivery.groupIdHex.equals(owner.groupIdHex, ignoreCase = true)
                        }
                    }
                } finally {
                    subscription?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { it.destroy() } } }
                }
                // A closed stream or a transient subscription failure must not leave the Members screen stale.
                delay(INVITE_DELIVERY_SUBSCRIPTION_RETRY_MS)
            }
        }
    }
    // An actual roster change can settle or withdraw an invitation, so the records are read again beside it. The
    // authoritative roster is the key: an optimistic removal changes nothing in MDK until it settles.
    val rosterIds =
        remember(controller.members) {
            controller.members.mapTo(HashSet(controller.members.size)) { it.memberIdHex.lowercase() }
        }
    LaunchedEffect(owned, rosterIds) { owned?.refresh() }
    return owned
}

/** One row below the roster: an invitation still in flight here, or one MDK holds Waiting for someone off it. */
internal data class GroupPendingInvite(
    val memberRef: String,
    val queued: Boolean,
)

/**
 * In-flight invitations first, then Waiting invitees no row already shows, deduplicated case-insensitively
 * so every emitted `(queued, memberRef)` key is unique for lazy-list rendering.
 */
internal fun groupPendingInvites(
    controller: ConversationController,
    deliveries: GroupInviteDeliveries?,
): List<GroupPendingInvite> =
    groupPendingInvites(
        pendingRefs = controller.pendingInviteMemberRefs,
        rosterIds = controller.members.map { it.memberIdHex },
        deliveries = deliveries,
    )

/**
 * Deduplicates [pendingRefs] and queued [deliveries] against [rosterIds] so neither duplicate pending refs
 * nor overlapping queued rows can emit colliding `(queued, memberRef)` keys.
 */
internal fun groupPendingInvites(
    pendingRefs: List<String>,
    rosterIds: List<String>,
    deliveries: GroupInviteDeliveries?,
): List<GroupPendingInvite> {
    val seenPending = HashSet<String>(pendingRefs.size)
    val distinctPending = pendingRefs.filter { seenPending.add(it.lowercase(Locale.ROOT)) }
    val queued =
        deliveries
            ?.let { queuedInviteesWithoutRow(it.deliveries, rosterIds + it.rosterAtRead, distinctPending) }
            .orEmpty()
    val seenQueued = HashSet<String>(queued.size)
    val distinctQueued =
        queued.filter { ref ->
            val key = ref.lowercase(Locale.ROOT)
            key !in seenPending && seenQueued.add(key)
        }
    return distinctPending.map { GroupPendingInvite(it, queued = false) } +
        distinctQueued.map { GroupPendingInvite(it, queued = true) }
}

/**
 * An unsent local invite offers Remove and Copy. An invite already handed to native still copies the key on tap.
 * A remote Waiting row is passive and shows only its wrapping status. Like the member rows, neither requests a picture
 * until the reader accepts this chat's own invite (#6279).
 */
@Composable
@Suppress("FunctionNaming")
internal fun GroupPendingInviteRow(
    appState: WhiteNoiseAppState,
    invite: GroupPendingInvite,
    controller: ConversationController,
    onCopy: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    val ref = invite.memberRef
    val accountRef = controller.conversationAccountRef
    val avatarUrl = appState.cachedContactAvatarSource(ref, accountRef)
    val allowRemoteAvatar = !controller.remotePictureBlockedFor(ref)
    if (invite.queued) {
        val status = invitationStatusLine(InviteDeliveryNote.Queued)
        val title = appState.cachedRosterTitle(accountRef, ref)
        PendingGroupInviteRow(title, null, ref, avatarUrl, null, status, allowRemoteAvatar)
        return
    }
    val label = controller.pendingInviteLabel(ref)
    val inviteNpub = label?.npub?.takeIf(String::isNotBlank) ?: appState.npubForDisplay(ref)
    val authoredName = appState.cachedRosterNameOrNull(accountRef, ref)?.takeIf(String::isNotBlank)
    val name =
        authoredName ?: label?.displayName?.takeIf(String::isNotBlank) ?: appState.cachedRosterTitle(accountRef, ref)
    val generatedPseudonym = appState.defaultPseudonymOrNull(ref).takeIf { authoredName == null }
    val normalized = name.trim().lowercase(Locale.ROOT)
    val nameCollides =
        normalized.isNotEmpty() &&
            controller.pendingInviteMemberRefs.any { other ->
                if (other.equals(ref, ignoreCase = true)) return@any false
                val otherName =
                    appState.cachedRosterNameOrNull(accountRef, other)?.takeIf(String::isNotBlank)
                        ?: controller.pendingInviteLabel(other)?.displayName?.takeIf(String::isNotBlank)
                        ?: appState.cachedRosterTitle(accountRef, other)
                otherName.trim().lowercase(Locale.ROOT) == normalized
            }
    val canCancel = controller.canCancelPendingInvite(ref)
    var menuOpen by remember(ref, canCancel) { mutableStateOf(false) }
    val onRowClick: (() -> Unit)? =
        if (canCancel) ({ menuOpen = true }) else inviteNpub.takeIf(String::isNotBlank)?.let { { onCopy(it) } }
    Box {
        val subtitle = pendingInviteSubtitle(name, inviteNpub, ref, generatedPseudonym, nameCollides)
        PendingGroupInviteRow(name, subtitle, ref, avatarUrl, onRowClick, allowRemoteAvatarFetch = allowRemoteAvatar)
        if (canCancel) {
            val copyLabel = stringResource(R.string.copy_public_key)
            val removeLabel = stringResource(R.string.remove)
            WhiteNoiseDropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                items =
                    buildList {
                        if (inviteNpub.isNotBlank()) add(WhiteNoiseMenuItem(copyLabel, { onCopy(inviteNpub) }))
                        add(WhiteNoiseMenuItem(removeLabel, { onCancel(ref) }, destructive = true))
                    },
            )
        }
    }
}

/**
 * Subtitle for a local pending invite row: plain "Invite pending" when [name] is a unique authored display name,
 * keeping the shortened [inviteNpub] fallback when the invitee is nameless, only has a [generatedPseudonym], or
 * collides with another pending invitee ([forceKeyFallback]).
 */
@Composable
internal fun pendingInviteSubtitle(
    name: String,
    inviteNpub: String,
    memberRef: String,
    generatedPseudonym: String? = null,
    forceKeyFallback: Boolean = false,
): String {
    val nameless =
        forceKeyFallback ||
            name.isBlank() ||
            abbreviatesPublicKey(name, inviteNpub) ||
            name.equals(memberRef, ignoreCase = true) ||
            name == IdentityFormatter.short(memberRef) ||
            (generatedPseudonym != null && name == generatedPseudonym)
    return if (nameless && inviteNpub.isNotBlank()) {
        stringResource(R.string.invite_pending, IdentityFormatter.short(inviteNpub))
    } else {
        stringResource(R.string.invite_pending_plain)
    }
}

/**
 * A member row's secondary line below the role: this account's invitation state for them, or null when it has none
 * to add. Unlike the one-line subtitle it wraps, so long translations stay whole at large font sizes.
 */
internal fun memberInvitationLine(
    deliveries: GroupInviteDeliveries?,
    memberIdHex: String,
    mutationPending: Boolean,
): (@Composable () -> Unit)? {
    val note = deliveries?.let { inviteDeliveryNote(it.deliveries, memberIdHex, mutationPending) } ?: return null
    return invitationStatusLine(note)
}

/** The wrapping secondary-text line naming [note], shared by member rows and Waiting invitee rows. */
internal fun invitationStatusLine(note: InviteDeliveryNote): @Composable () -> Unit =
    {
        Text(
            inviteDeliveryLabel(note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

/**
 * Separate sibling button inside the member card so the inviter can copy inbox-relay fix instructions without nesting
 * a clickable control inside [PersonRow]'s profile-open click target.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MemberInboxInstructionsAction(
    memberIdHex: String,
    @StringRes instructionsRes: Int,
    onCopy: (String) -> Unit,
) {
    val instructions = stringResource(instructionsRes)
    TextButton(
        onClick = { onCopy(instructions) },
        modifier =
            Modifier
                .padding(start = 56.dp, end = 16.dp, bottom = 4.dp)
                .testTag("group-member-copy-inbox.$memberIdHex"),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_content_copy),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.new_message_copy_inbox_instructions))
    }
}

/** Localized member-row copy for [note], preserving MDK's typed delivery problem without leaking relay addresses. */
@Composable
internal fun inviteDeliveryLabel(note: InviteDeliveryNote): String =
    when (note) {
        InviteDeliveryNote.Queued -> stringResource(R.string.toast_invitation_queued)
        InviteDeliveryNote.Sending -> stringResource(R.string.toast_invitation_sending)
        is InviteDeliveryNote.Delayed -> stringResource(delayedDeliveryLabelRes(note.problem))
        is InviteDeliveryNote.Undeliverable -> stringResource(undeliverableDeliveryLabelRes(note.cause))
        is InviteDeliveryNote.PartlyStored ->
            pluralStringResource(
                R.plurals.group_member_invitation_partly_stored,
                note.devices,
                note.stored,
                note.devices,
            )
    }

/** Chooses the delayed-delivery string matching MDK's typed [problem] while retries continue. */
private fun delayedDeliveryLabelRes(problem: InviteDeliveryProblemFfi?): Int =
    when (problem) {
        InviteDeliveryProblemFfi.NO_INBOX_RELAYS -> R.string.group_member_invitation_delayed_no_inbox
        InviteDeliveryProblemFfi.REFUSED_BY_RELAYS,
        InviteDeliveryProblemFfi.PROOF_OF_WORK_REQUIRED,
        InviteDeliveryProblemFfi.TOO_LARGE,
        -> R.string.group_member_invitation_delayed_refused
        InviteDeliveryProblemFfi.RELAYS_UNREACHABLE,
        InviteDeliveryProblemFfi.INBOX_LOOKUP_FAILED,
        -> R.string.group_member_invitation_delayed_unreachable
        InviteDeliveryProblemFfi.MIXED -> R.string.group_member_invitation_delayed_mixed
        InviteDeliveryProblemFfi.KEY_PACKAGE_RETIRED,
        null,
        -> R.string.group_member_invitation_delayed
    }

/** Chooses the undeliverable string matching MDK's typed [cause] once retries stop. */
private fun undeliverableDeliveryLabelRes(cause: InviteDeliveryProblemFfi?): Int =
    when (cause) {
        InviteDeliveryProblemFfi.NO_INBOX_RELAYS -> R.string.group_member_invitation_undeliverable_no_inbox
        InviteDeliveryProblemFfi.REFUSED_BY_RELAYS,
        InviteDeliveryProblemFfi.PROOF_OF_WORK_REQUIRED,
        -> R.string.group_member_invitation_undeliverable_refused
        InviteDeliveryProblemFfi.RELAYS_UNREACHABLE,
        InviteDeliveryProblemFfi.INBOX_LOOKUP_FAILED,
        -> R.string.group_member_invitation_undeliverable_unreachable
        InviteDeliveryProblemFfi.MIXED -> R.string.group_member_invitation_undeliverable_mixed
        InviteDeliveryProblemFfi.TOO_LARGE -> R.string.error_invite_welcome_too_large
        InviteDeliveryProblemFfi.KEY_PACKAGE_RETIRED,
        null,
        -> R.string.group_member_invitation_undeliverable
    }
