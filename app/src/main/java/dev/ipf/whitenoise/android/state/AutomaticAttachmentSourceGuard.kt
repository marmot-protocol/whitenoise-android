package dev.ipf.whitenoise.android.state

import android.util.Log
import kotlinx.coroutines.sync.withPermit

/** Matches canonical 64-character hex Nostr public keys accepted by MDK's block-list lookup. */
private val SENDER_ACCOUNT_ID_HEX = Regex("^[0-9a-fA-F]{64}$")

/**
 * Confirms [groupIdHex] is an accepted group (`pendingConfirmation == false`) before automatic attachment
 * scheduling or downloads proceed. Fails closed when the group record cannot be resolved or still awaits
 * local acceptance, preventing unconsented network fetches for pending invites.
 */
internal suspend fun WhiteNoiseAppState.automaticAttachmentGroupHold(
    accountRef: String,
    groupIdHex: String,
): AutomaticAttachmentHold? {
    val details =
        runCatchingCancellable {
            marmotIo { groupDetails(accountRef, groupIdHex) }
        }.getOrNull() ?: return AutomaticAttachmentHold.GroupUnavailable
    return if (details.group.pendingConfirmation) AutomaticAttachmentHold.PendingInvite else null
}

/**
 * Confirms [senderAccountIdHex] is not blocked by [accountRef] before automatic attachment scheduling or
 * downloads proceed. Returns [AutomaticAttachmentHold.BlockedSender] when the sender is confirmed blocked
 * (or blank while [requireSender] is true) and [AutomaticAttachmentHold.BlockStateUnavailable] when the
 * block state cannot be read (`null`) so durable work can retry without starting any network fetch.
 */
internal suspend fun WhiteNoiseAppState.automaticAttachmentSenderHold(
    accountRef: String,
    senderAccountIdHex: String?,
    requireSender: Boolean = false,
): AutomaticAttachmentHold? {
    val sender = senderAccountIdHex?.trim()?.takeIf { it.isNotEmpty() }
    if (sender == null) {
        return if (requireSender) AutomaticAttachmentHold.BlockedSender else null
    }
    val blockHold =
        when (isUserBlocked(accountRef, sender)) {
            false -> null
            true -> AutomaticAttachmentHold.BlockedSender
            null -> AutomaticAttachmentHold.BlockStateUnavailable
        }
    return blockHold ?: automaticAttachmentTrustedSenderHold(accountRef, sender, requireSender)
}

/**
 * Evaluates both source-authorization guards (confirmed accepted group and unblocked sender) for automatic
 * attachment work. Returns null only when the group is confirmed `pendingConfirmation == false` and the
 * sender is confirmed unblocked.
 */
internal suspend fun WhiteNoiseAppState.automaticAttachmentSourceHold(
    accountRef: String,
    groupIdHex: String,
    senderAccountIdHex: String?,
    requireSender: Boolean = false,
): AutomaticAttachmentHold? =
    automaticAttachmentGroupHold(accountRef, groupIdHex)
        ?: automaticAttachmentSenderHold(accountRef, senderAccountIdHex, requireSender)

/**
 * Maps a source-authorization hold to the durable worker exception that matches its permanence:
 * transient read failures ([AutomaticAttachmentHold.GroupUnavailable],
 * [AutomaticAttachmentHold.BlockStateUnavailable], and [AutomaticAttachmentHold.TrustPolicyUnavailable]) throw
 * [AttachmentSourceUnavailableException] so the worker fails closed and retries once, while confirmed refusals
 * ([AutomaticAttachmentHold.PendingInvite], [AutomaticAttachmentHold.BlockedSender], and
 * [AutomaticAttachmentHold.UntrustedSender]) throw [AttachmentAutomaticPolicyDeferredException] and finish cleanly.
 */
internal fun AutomaticAttachmentHold.toDurableException(type: MediaAutoDownloadType?): Throwable =
    when (this) {
        AutomaticAttachmentHold.GroupUnavailable,
        AutomaticAttachmentHold.BlockStateUnavailable,
        AutomaticAttachmentHold.TrustPolicyUnavailable,
        -> AttachmentSourceUnavailableException(this)
        else -> AttachmentAutomaticPolicyDeferredException(type = type, hold = this)
    }

/**
 * Runs pre-lookup guards for durable automatic work: returns true when [request] is already cached locally,
 * throws when the account policy refuses automatic work or group acceptance cannot be confirmed, and returns
 * false when the authoritative attachment lookup may proceed.
 */
internal suspend fun WhiteNoiseAppState.prepareAutomaticDurableDownload(request: AttachmentTransferRequest): Boolean {
    if (request.sourceMessageIdHex != null && hasCachedAttachmentAfterHydration(request)) return true
    // Account-wide holds are decided before the history lookup the type check needs.
    automaticAttachmentPolicy(request.accountRef).accountHold()?.let { hold ->
        throw AttachmentAutomaticPolicyDeferredException(type = null, hold = hold)
    }
    automaticAttachmentGroupHold(request.accountRef, request.groupIdHex)?.let { hold ->
        throw hold.toDurableException(type = null)
    }
    return false
}

/**
 * The receipt scheduling both receipt sources share, for one received message of [accountRef]'s group
 * [groupIdHex]: claims the message first so duplicate receipt sources perform at most one bounded source
 * check and history lookup inside [receiptLookupGate], releases the claim on holds or failures so transient
 * reads or later acceptance can retry, and queues each unblocked slot under its own type's policy.
 */
@Suppress("ReturnCount") // Policy, claim, source authorization and lookup failures each end the receipt early.
internal suspend fun WhiteNoiseAppState.scheduleReceivedMessageAttachments(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
    receivedAtMillis: Long,
    senderAccountIdHex: String?,
) {
    val policy = automaticAttachmentPolicy(accountRef)
    val wanted = policy.receiptTypes()
    if (wanted.isEmpty()) {
        Log.i(INCOMING_ATTACHMENT_TAG, "attachment_receipt_skipped reason=${policy.receiptSkipReason().reason}")
        return
    }
    // The notification and the runtime event may both report this message; only the first runs its checks and lookup.
    if (!receiptClaims.claim(accountRef, messageIdHex)) return
    // Only pre-check a canonical 64-char hex sender hint; non-hex or absent hints defer to the authoritative
    // `entry.sender` returned by `receivedMessageAttachments`, which still fails closed per slot below.
    val preLookupSenderHint = senderAccountIdHex?.trim()?.takeIf(SENDER_ACCOUNT_ID_HEX::matches)
    var preLookupHold: AutomaticAttachmentHold? = null
    val lookup =
        runCatchingCancellable {
            // Both receipt sources share one bound, so a catch-up burst cannot fan out unbounded reads.
            receiptLookupGate.withPermit {
                val sourceHold = automaticAttachmentSourceHold(accountRef, groupIdHex, preLookupSenderHint)
                if (sourceHold != null) {
                    preLookupHold = sourceHold
                    null
                } else {
                    receivedMessageAttachments(accountRef, groupIdHex, messageIdHex, receivedAtMillis)
                }
            }
        }.onFailure {
            // A failed check or lookup releases its claim, so the other source, or a later receipt, can try again.
            receiptClaims.release(accountRef, messageIdHex)
            Log.w(INCOMING_ATTACHMENT_TAG, "attachment_receipt_lookup_failed type=${it.javaClass.simpleName}")
        }.getOrNull()
    val hold = preLookupHold
    if (hold != null) {
        receiptClaims.release(accountRef, messageIdHex)
        Log.i(INCOMING_ATTACHMENT_TAG, "attachment_receipt_skipped reason=${hold.reason}")
        return
    }
    if (lookup == null) return
    val (eligibleByType, held) = lookup.attachments.partition { it.type in wanted }
    val senderFilter = filterUnblockedReceiptAttachments(accountRef, preLookupSenderHint, eligibleByType)
    val eligible = senderFilter.allowed
    // A slot whose durable enqueue fails, now or when its operation completes, releases the claim, so the other
    // source or a later receipt schedules it again rather than finding the message already handled.
    val releaseClaim = { receiptClaims.release(accountRef, messageIdHex) }
    eligible.forEach {
        enqueueAttachmentDownload(
            it.request,
            networkType = policy.networkType(it.type),
            type = it.type,
            onAutomaticNotQueued = releaseClaim,
        )
        startReceiptDownload(it)
    }
    // The claim only stands for a lookup that settled every slot. A held type, a transient sender block-state read
    // failure, or a read the budget cut short leaves work a later receipt may still schedule, so it must look again.
    val incomplete = lookup.end == ReceiptLookupEnd.Exhausted || lookup.end == ReceiptLookupEnd.Unavailable
    if (held.isNotEmpty() || incomplete || senderFilter.hadTransientFailure) {
        receiptClaims.release(accountRef, messageIdHex)
    }
    logReceiptScheduling(policy, lookup, eligible, held)
}

/** Result of filtering resolved receipt attachments against the account's block list. */
private data class ReceiptSenderFilterResult(
    val allowed: List<IncomingAttachment>,
    val hadTransientFailure: Boolean,
)

/**
 * Verifies each resolved history slot's own sender when it was not already cleared as [verifiedSenderHex].
 * Fails closed when a slot's sender is blocked, unreadable, or blank while [verifiedSenderHex] was absent,
 * and reports whether any slot hit a transient block-list read failure so the receipt claim can be released.
 */
private suspend fun WhiteNoiseAppState.filterUnblockedReceiptAttachments(
    accountRef: String,
    verifiedSenderHex: String?,
    attachments: List<IncomingAttachment>,
): ReceiptSenderFilterResult {
    if (attachments.isEmpty()) return ReceiptSenderFilterResult(emptyList(), hadTransientFailure = false)
    val cleared = verifiedSenderHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val senderHolds = mutableMapOf<String, AutomaticAttachmentHold?>()
    cleared?.let { senderHolds[it] = null }
    val allowed = ArrayList<IncomingAttachment>(attachments.size)
    var hadTransientFailure = false
    for (attachment in attachments) {
        val entrySender = attachment.sender.trim()
        val key = entrySender.lowercase()
        val hold =
            when {
                key.isEmpty() -> if (cleared != null) null else AutomaticAttachmentHold.BlockedSender
                else ->
                    senderHolds.getOrPut(key) {
                        automaticAttachmentSenderHold(accountRef, entrySender, requireSender = true)
                    }
            }
        when (hold) {
            null -> allowed.add(attachment)
            AutomaticAttachmentHold.BlockStateUnavailable,
            AutomaticAttachmentHold.TrustPolicyUnavailable,
            -> hadTransientFailure = true
            else -> Unit
        }
    }
    return ReceiptSenderFilterResult(allowed, hadTransientFailure)
}

/**
 * Logs one receipt's outcome without attachment identity: queued work, the part of it waiting for an allowed
 * network, held types, and how the history read ended. A text message's ordinary read logs nothing.
 */
private fun logReceiptScheduling(
    policy: AutomaticAttachmentPolicy,
    lookup: ReceiptAttachmentLookup,
    eligible: List<IncomingAttachment>,
    held: List<IncomingAttachment>,
) {
    val incomplete = lookup.end == ReceiptLookupEnd.Exhausted || lookup.end == ReceiptLookupEnd.Unavailable
    if (lookup.attachments.isEmpty() && !incomplete) return
    val waiting = eligible.count { policy.hold(it.type) != null }
    val heldTypes =
        held
            .map { it.type.preferenceKey }
            .distinct()
            .sorted()
            .joinToString(",")
    Log.i(
        INCOMING_ATTACHMENT_TAG,
        "attachment_receipt_scheduled queued=${eligible.size} waiting=$waiting held=${held.size} " +
            "held_types=$heldTypes pages=${lookup.pages} end=${lookup.end.key}",
    )
}
