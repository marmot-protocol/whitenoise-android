@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation
import dev.ipf.whitenoise.android.media.canForwardLocalOnly
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Identifies one attachment slot on a conversation message for batched local-availability probing. */
internal data class ForwardLocalAttachmentSlot(
    val messageIdHex: String,
    val attachmentIndex: Int,
)

/** Per-slot settled native-probe verdict bound to one account, runtime generation and cache revision. */
internal data class ForwardNativeSlotVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val available: Boolean,
    val authoritative: Boolean,
)

/** Availability indices paired with whether every native query completed without error or owner change. */
internal data class ForwardLocalProbeOutcome(
    val available: Set<Int>,
    val authoritative: Boolean,
)

/** Slot-level availability paired with whether every native query completed without error or owner change. */
internal data class ForwardLocalSlotProbeOutcome(
    val available: Set<ForwardLocalAttachmentSlot>,
    val authoritative: Boolean,
)

internal const val FORWARD_INDETERMINATE_RETRY_LIMIT = 2
internal const val FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS = 250L
internal const val FORWARD_NATIVE_FRESHNESS_INTERVAL_MS = 60_000L

/**
 * Waits [intervalMs] before the next periodic check of retained bytes, and longer while [lifecycle] is stopped, so a
 * hidden screen reads nothing. A check whose timer finished while the screen was stopped runs once the screen starts
 * again. A null [lifecycle] never holds the check back.
 */
internal suspend fun awaitNextForwardFreshnessCheck(
    intervalMs: Long,
    lifecycle: Lifecycle?,
) {
    delay(intervalMs)
    lifecycle?.currentStateFlow?.first { it.isAtLeast(Lifecycle.State.STARTED) }
}

/** Tri-state live non-cache source validation for an open or restored media or text forward payload. */
internal enum class ForwardMediaSourceState {
    /** Authoritative timeline state for this source message has not been established yet. */
    Pending,

    /** Source message is present, unchanged, non-expired and forward-eligible aside from local bytes. */
    Valid,

    /** Source message was deleted, edited, expired, invalidated or otherwise changed from the captured payload. */
    Invalid,
    ;

    companion object {
        /** Projects [liveItem] without cache gating and compares it against [payload]. */
        internal fun validateLoadedItem(
            controller: ConversationController,
            liveItem: TimelineMessage,
            payload: ForwardMessagePayload.Media,
            liveEdit: dev.ipf.whitenoise.android.core.EditState?,
            nowSeconds: ULong,
        ): ForwardMediaSourceState {
            val invalid =
                liveItem.projected?.deleted == true ||
                    liveItem.projected?.invalidationStatus != null ||
                    liveItem.projected?.let(::usesPersistedFailurePresentation) == true
            val committed = liveItem.status == MessageStatus.Received || liveItem.status == MessageStatus.Sent
            return when {
                liveItem.isInitialSeed -> Pending
                invalid || !committed -> Invalid
                else -> {
                    val record = liveItem.record
                    val attachments = controller.attachmentSetFor(liveItem)
                    val eligibility =
                        MessageProjector.forwardEligibility(
                            message = record,
                            accepted = attachments.accepted,
                            rejected = attachments.rejected,
                            editedText = liveEdit?.latestText?.takeIf { record.kind == FORWARD_CHAT_MESSAGE_KIND },
                            cachedAttachmentIndices = attachments.accepted.mapTo(mutableSetOf()) { it.index },
                            retainedLocalOnlyIndices = attachments.nativeOnlyForwardCandidateIndices(),
                            nativeSourceMessageIdHex = liveItem.projected?.sourceMessageIdHex,
                            nowSeconds = nowSeconds,
                        )
                    val live = (eligibility as? ForwardEligibility.Eligible)?.payload as? ForwardMessagePayload.Media
                    if (live != null && matchesForwardMediaPayload(live, payload)) Valid else Invalid
                }
            }
        }
    }
}

/**
 * Compares two media forward payloads on every forward-relevant field while ignoring derived display metadata
 * (`displayName`) so persisted requests written before `displayName` serialization still match live MDK rows.
 */
internal fun matchesForwardMediaPayload(
    live: ForwardMessagePayload.Media,
    expected: ForwardMessagePayload.Media,
): Boolean =
    live.sourceGroupIdHex == expected.sourceGroupIdHex &&
        live.sourceMessageIdHex == expected.sourceMessageIdHex &&
        live.caption == expected.caption &&
        live.expiresAtSeconds == expected.expiresAtSeconds &&
        live.attachments.size == expected.attachments.size &&
        live.attachments.zip(expected.attachments).all { (left, right) ->
            val nativeSourceMatches =
                left.nativeSourceMessageIdHex == null ||
                    right.nativeSourceMessageIdHex == null ||
                    left.nativeSourceMessageIdHex.equals(right.nativeSourceMessageIdHex, ignoreCase = true)
            left.attachmentIndex == right.attachmentIndex &&
                left.reference?.copy(displayName = "") == right.reference?.copy(displayName = "") &&
                nativeSourceMatches
        }

/**
 * Revalidates non-cache media state directly against [ConversationController] as a tri-state verdict so startup
 * seeds and unloaded older rows stay [ForwardMediaSourceState.Pending] instead of falsely approving or discarding.
 */
@Suppress("ReturnCount") // Early exits separate Invalid, Pending and authoritative Valid verdicts cleanly.
internal fun ConversationController.validateLiveMediaForwardPayload(
    payload: ForwardMessagePayload.Media,
    allowOffWindowRetained: Boolean,
    nowSeconds: ULong = (System.currentTimeMillis() / FORWARD_MILLIS_PER_SECOND).toULong(),
): ForwardMediaSourceState {
    val id = payload.sourceMessageIdHex
    val account = boundAccountRef
    val hiddenIds = account?.let { appState.hiddenMessageIdsInGroupOrNull(it, group.groupIdHex) }
    val liveEdit = editsByTarget[id]
    if (isLiveMediaPayloadInvalid(id, payload, hiddenIds, liveEdit, nowSeconds)) {
        return ForwardMediaSourceState.Invalid
    }
    if (account != null && hiddenIds == null) return ForwardMediaSourceState.Pending
    if (!hasPublishedAuthoritativeTimeline || initialTimelineSeedActive) return ForwardMediaSourceState.Pending
    val liveItem = timeline.firstOrNull { it.record.messageIdHex == id }
    return if (liveItem == null) {
        if (allowOffWindowRetained) ForwardMediaSourceState.Valid else ForwardMediaSourceState.Pending
    } else {
        ForwardMediaSourceState.validateLoadedItem(this, liveItem, payload, liveEdit, nowSeconds)
    }
}

/** Returns true when local controller state definitely invalidates [payload] (removed, hidden, expired or edited). */
private fun ConversationController.isLiveMediaPayloadInvalid(
    messageIdHex: String,
    payload: ForwardMessagePayload.Media,
    hiddenIds: Set<String>?,
    liveEdit: dev.ipf.whitenoise.android.core.EditState?,
    nowSeconds: ULong,
): Boolean {
    val hidden = hiddenIds != null && !isTimelineMessageVisible(messageIdHex, hiddenIds)
    val removed = messageIdHex in deletedMessageIds || messageIdHex in pendingTimelineRemovedMessageIds || hidden
    val expired = payload.expiresAtSeconds?.let { it > 0uL && nowSeconds >= it } == true
    val captionEdited = liveEdit != null && liveEdit.latestText.takeIf { it.isNotBlank() } != payload.caption
    return removed || expired || captionEdited
}

private const val FORWARD_MILLIS_PER_SECOND = 1000L
private const val FORWARD_CHAT_MESSAGE_KIND = 9uL

/**
 * Checks which [candidateIndices] of [messageIdHex] have readable local bytes in Android's host cache or
 * MarmotKit's retained attachment store without starting network downloads or returning attachment bytes to Kotlin.
 */
internal suspend fun ConversationController.resolveLocalForwardAttachmentIndices(
    messageIdHex: String,
    candidateIndices: List<Int>,
    nativeOnlyIndices: Set<Int> = emptySet(),
): Set<Int> =
    resolveLocalForwardAttachmentIndicesWithStatus(
        messageIdHex = messageIdHex,
        candidateIndices = candidateIndices,
        nativeOnlyIndices = nativeOnlyIndices,
    ).available

/**
 * Like [resolveLocalForwardAttachmentIndices], also reporting whether every native query completed cleanly so
 * callers avoid caching transient failures as permanent misses.
 */
internal suspend fun ConversationController.resolveLocalForwardAttachmentIndicesWithStatus(
    messageIdHex: String,
    candidateIndices: List<Int>,
    nativeOnlyIndices: Set<Int> = emptySet(),
): ForwardLocalProbeOutcome {
    if (candidateIndices.isEmpty()) return ForwardLocalProbeOutcome(emptySet(), authoritative = true)
    val slots = candidateIndices.distinct().map { ForwardLocalAttachmentSlot(messageIdHex, it) }
    val nativeOnlySlots =
        nativeOnlyIndices.mapTo(mutableSetOf()) { ForwardLocalAttachmentSlot(messageIdHex, it) }
    val outcome = resolveLocalForwardAttachmentSlotsWithStatus(slots, nativeOnlySlots)
    return ForwardLocalProbeOutcome(
        available = outcome.available.mapTo(mutableSetOf()) { it.attachmentIndex },
        authoritative = outcome.authoritative,
    )
}

/**
 * Resolves local forward availability across [slots] in one off-main pass: checks host memory and disk caches first
 * for reference-backed slots, then batches any remaining slots (and all [nativeOnlySlots]) through
 * `attachmentLocalAssets` in chunks of [NATIVE_ATTACHMENT_TARGET_LIMIT]. Never triggers network acquisition or
 * returns plaintext bytes to Kotlin, and discards late results after an account or runtime change.
 */
internal suspend fun ConversationController.resolveLocalForwardAttachmentSlots(
    slots: List<ForwardLocalAttachmentSlot>,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot> = emptySet(),
    sourceMessageIdByMessage: Map<String, String> = emptyMap(),
): Set<ForwardLocalAttachmentSlot> =
    resolveLocalForwardAttachmentSlotsWithStatus(
        slots = slots,
        nativeOnlySlots = nativeOnlySlots,
        sourceMessageIdByMessage = sourceMessageIdByMessage,
    ).available

/** Slot-level availability probe returning both verified slots and whether all host/native checks settled cleanly. */
internal suspend fun ConversationController.resolveLocalForwardAttachmentSlotsWithStatus(
    slots: List<ForwardLocalAttachmentSlot>,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot> = emptySet(),
    sourceMessageIdByMessage: Map<String, String> = emptyMap(),
): ForwardLocalSlotProbeOutcome {
    val account = boundAccountRef
    if (slots.isEmpty() || account == null || appState.activeAccountRef != account) {
        return ForwardLocalSlotProbeOutcome(emptySet(), authoritative = slots.isEmpty())
    }
    val generation = appState.runtimeGeneration
    val groupIdHex = group.groupIdHex
    val uniqueSlots = slots.distinct()
    val available =
        uniqueSlots.filterTo(mutableSetOf()) { slot ->
            slot !in nativeOnlySlots && hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
        }
    val missingAfterSync = uniqueSlots.filterNot(available::contains)
    val hostCandidates = missingAfterSync.filterNot(nativeOnlySlots::contains)
    val directNativeSlots = missingAfterSync.filter(nativeOnlySlots::contains)
    val hostProbe = probeHydratedHostSlots(account, groupIdHex, hostCandidates, available)
    val stillMissing = hostProbe.stillMissing + directNativeSlots
    var authoritative = true
    if (stillMissing.isNotEmpty()) {
        authoritative =
            ownsForwardProbe(account, generation, groupIdHex) &&
            probeNativeRetainedSlots(
                account = account,
                generation = generation,
                groupIdHex = groupIdHex,
                slots = stillMissing,
                nativeOnlySlots = nativeOnlySlots,
                sourceMessageIdByMessage = sourceMessageIdByMessage,
                available = available,
            )
    }
    if (hostProbe.unresolvedSlots.any { it !in available }) {
        authoritative = false
    }
    val stillOwned = ownsForwardProbe(account, generation, groupIdHex)
    return ForwardLocalSlotProbeOutcome(
        available = if (stillOwned) available else emptySet(),
        authoritative = stillOwned && authoritative,
    )
}

/** True while this controller still represents the same active account, runtime generation and group. */
internal fun ConversationController.ownsForwardProbe(
    account: String,
    generation: Int,
    groupIdHex: String,
): Boolean =
    appState.activeAccountRef == account &&
        appState.runtimeGeneration == generation &&
        group.groupIdHex == groupIdHex

/**
 * Queries MarmotKit's retained attachment metadata in bounded batches without starting downloads or returning
 * plaintext bytes to Kotlin. Presence requires a non-null verification verdict (and [canForwardLocalOnly] for
 * rejected-descriptor slots without a remote reference); `AppStateForwardTransport` enforces verification on
 * the forward path as well. Off-window targets are resolved in one native history scan rather than scanning
 * history per attachment. Returns false if any history scan or native chunk failed transiently.
 */
@Suppress("ReturnCount", "LongParameterList") // Early exits fail closed on owner loss before further FFI work.
private suspend fun ConversationController.probeNativeRetainedSlots(
    account: String,
    generation: Int,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot>,
    sourceMessageIdByMessage: Map<String, String>,
    available: MutableSet<ForwardLocalAttachmentSlot>,
): Boolean {
    val resolved =
        resolveForwardNativeTargets(account, generation, groupIdHex, slots, sourceMessageIdByMessage) ?: return false
    var allSucceeded = resolved.authoritative
    resolved.targets.chunked(NATIVE_ATTACHMENT_TARGET_LIMIT).forEach { chunk ->
        if (!ownsForwardProbe(account, generation, groupIdHex)) return false
        val assets =
            runCatchingCancellable {
                appState.marmotIo {
                    attachmentLocalAssets(account, groupIdHex, chunk.map { it.target.toFfi() })
                }
            }.getOrNull()
        if (assets == null || assets.size != chunk.size) {
            allSucceeded = false
            return@forEach
        }
        chunk.forEachIndexed { index, entry ->
            val asset = assets[index]
            val verification = asset.verification
            val usable =
                asset.reference != null &&
                    verification != null &&
                    (entry.slot !in nativeOnlySlots || verification.canForwardLocalOnly())
            if (usable) {
                available += entry.slot
            }
        }
    }
    return allSucceeded
}
