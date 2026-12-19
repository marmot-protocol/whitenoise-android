@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.forwardMediaNeedsLocalBytes
import dev.ipf.whitenoise.android.core.usesPersistedFailurePresentation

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

/** Resolved native target paired with its originating forward slot for one batched FFI query. */
private data class ResolvedForwardNativeSlot(
    val slot: ForwardLocalAttachmentSlot,
    val target: NativeAttachmentTarget,
)

/** Local-bytes attachment slots on a media forward payload whose availability must be confirmed locally. */
internal fun ForwardMessagePayload.Media.localForwardSlots(): List<ForwardLocalAttachmentSlot> =
    attachments.mapNotNull { attachment ->
        ForwardLocalAttachmentSlot(sourceMessageIdHex, attachment.attachmentIndex)
            .takeIf { forwardMediaNeedsLocalBytes(attachment.reference) }
    }

/** Tri-state live non-cache source validation for an open or restored media forward payload. */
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
                    val references = controller.mediaReferencesFor(liveItem)
                    val eligibility =
                        MessageProjector.forwardEligibility(
                            message = record,
                            mediaReferences = references,
                            editedText = liveEdit?.latestText?.takeIf { record.kind == FORWARD_CHAT_MESSAGE_KIND },
                            cachedAttachmentIndices = references.indices.toSet(),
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
            left.attachmentIndex == right.attachmentIndex &&
                left.reference.copy(displayName = "") == right.reference.copy(displayName = "")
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
    val removed = id in deletedMessageIds || id in pendingTimelineRemovedMessageIds
    val expired = payload.expiresAtSeconds?.let { it > 0uL && nowSeconds >= it } == true
    val liveEdit = editsByTarget[id]
    val captionEdited = liveEdit != null && liveEdit.latestText.takeIf { it.isNotBlank() } != payload.caption
    if (removed || expired || captionEdited) return ForwardMediaSourceState.Invalid
    if (!hasPublishedAuthoritativeTimeline || initialTimelineSeedActive) return ForwardMediaSourceState.Pending
    val liveItem = timeline.firstOrNull { it.record.messageIdHex == id }
    return if (liveItem == null) {
        if (allowOffWindowRetained) ForwardMediaSourceState.Valid else ForwardMediaSourceState.Pending
    } else {
        ForwardMediaSourceState.validateLoadedItem(this, liveItem, payload, liveEdit, nowSeconds)
    }
}

private const val FORWARD_MILLIS_PER_SECOND = 1000L
private const val FORWARD_CHAT_MESSAGE_KIND = 9uL

/** Indices on [item] whose forward eligibility depends on local bytes rather than remote locators. */
internal fun ConversationController.forwardLocalCandidateIndices(item: TimelineMessage): List<Int> =
    attachmentsFor(item).mapNotNull { entry ->
        entry.index.takeIf { forwardMediaNeedsLocalBytes(entry.value) }
    }

/**
 * Checks which [candidateIndices] of [messageIdHex] have readable local bytes in Android's host cache or
 * MarmotKit's retained attachment store without starting network downloads or returning attachment bytes to Kotlin.
 */
internal suspend fun ConversationController.resolveLocalForwardAttachmentIndices(
    messageIdHex: String,
    candidateIndices: List<Int>,
): Set<Int> = resolveLocalForwardAttachmentIndicesWithStatus(messageIdHex, candidateIndices).available

/**
 * Like [resolveLocalForwardAttachmentIndices], also reporting whether every native query completed cleanly so
 * callers avoid caching transient failures as permanent misses.
 */
internal suspend fun ConversationController.resolveLocalForwardAttachmentIndicesWithStatus(
    messageIdHex: String,
    candidateIndices: List<Int>,
): ForwardLocalProbeOutcome {
    if (candidateIndices.isEmpty()) return ForwardLocalProbeOutcome(emptySet(), authoritative = true)
    val slots = candidateIndices.distinct().map { ForwardLocalAttachmentSlot(messageIdHex, it) }
    val outcome = resolveLocalForwardAttachmentSlotsWithStatus(slots)
    return ForwardLocalProbeOutcome(
        available = outcome.available.mapTo(mutableSetOf()) { it.attachmentIndex },
        authoritative = outcome.authoritative,
    )
}

/**
 * Resolves local forward availability across [slots] in one off-main pass: checks host memory and disk caches first,
 * then batches any remaining slots through `attachmentLocalAssets` in chunks of [NATIVE_ATTACHMENT_TARGET_LIMIT].
 * Never triggers network acquisition or returns plaintext bytes to Kotlin, and discards late results after an
 * account or runtime change.
 */
@Suppress("MaxLineLength") // Single-parameter signature kept on one line by ktlint.
internal suspend fun ConversationController.resolveLocalForwardAttachmentSlots(slots: List<ForwardLocalAttachmentSlot>): Set<ForwardLocalAttachmentSlot> =
    resolveLocalForwardAttachmentSlotsWithStatus(slots).available

/** Slot-level availability probe returning both verified slots and whether all native batches succeeded cleanly. */
internal suspend fun ConversationController.resolveLocalForwardAttachmentSlotsWithStatus(
    slots: List<ForwardLocalAttachmentSlot>,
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
            hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
        }
    val missingAfterSync = uniqueSlots.filterNot(available::contains)
    var authoritative = true
    if (missingAfterSync.isNotEmpty()) {
        val stillMissing = probeHydratedHostSlots(account, groupIdHex, missingAfterSync, available)
        if (stillMissing.isNotEmpty()) {
            authoritative =
                ownsForwardProbe(account, generation, groupIdHex) &&
                probeNativeRetainedSlots(account, generation, groupIdHex, stillMissing, available)
        }
    }
    val stillOwned = ownsForwardProbe(account, generation, groupIdHex)
    return ForwardLocalSlotProbeOutcome(
        available = if (stillOwned) available else emptySet(),
        authoritative = stillOwned && authoritative,
    )
}

/** True while this controller still represents the same active account, runtime generation and group. */
private fun ConversationController.ownsForwardProbe(
    account: String,
    generation: Int,
    groupIdHex: String,
): Boolean =
    appState.activeAccountRef == account &&
        appState.runtimeGeneration == generation &&
        group.groupIdHex == groupIdHex

/** Hydrates host disk availability for [slots] off-main and returns those still absent from host storage. */
private suspend fun ConversationController.probeHydratedHostSlots(
    account: String,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    available: MutableSet<ForwardLocalAttachmentSlot>,
): List<ForwardLocalAttachmentSlot> {
    val stillMissing = mutableListOf<ForwardLocalAttachmentSlot>()
    for (slot in slots) {
        val request =
            AttachmentTransferRequest(
                accountRef = account,
                groupIdHex = groupIdHex,
                messageIdHex = slot.messageIdHex,
                attachmentIndex = slot.attachmentIndex,
                sourceMessageIdHex = nativeAttachmentSourceId(slot.messageIdHex),
            )
        val inHost =
            runCatchingCancellable { appState.hasHostCachedAttachmentAfterHydration(request) }
                .getOrDefault(false)
        if (inHost) available += slot else stillMissing += slot
    }
    return stillMissing
}

/**
 * Queries MarmotKit's retained attachment metadata in bounded batches without starting downloads or returning
 * plaintext bytes to Kotlin. Presence requires a non-null verification verdict (matching
 * `NativeAttachmentLocalAccess`); `AppStateForwardTransport` enforces `requireForwardable()` on the forward
 * path just like locator-backed attachments. Returns false if any target lookup or native chunk failed.
 */
@Suppress("ReturnCount") // Early exits fail closed on owner loss without starting further FFI work.
private suspend fun ConversationController.probeNativeRetainedSlots(
    account: String,
    generation: Int,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    available: MutableSet<ForwardLocalAttachmentSlot>,
): Boolean {
    var allSucceeded = true
    val resolved =
        slots.mapNotNull { slot ->
            if (!ownsForwardProbe(account, generation, groupIdHex)) return false
            val request =
                AttachmentTransferRequest(
                    accountRef = account,
                    groupIdHex = groupIdHex,
                    messageIdHex = slot.messageIdHex,
                    attachmentIndex = slot.attachmentIndex,
                    sourceMessageIdHex = nativeAttachmentSourceId(slot.messageIdHex),
                )
            val target =
                runCatchingCancellable { appState.resolveNativeAttachmentTarget(request) }.getOrNull()
            if (target == null) {
                allSucceeded = false
                null
            } else {
                ResolvedForwardNativeSlot(slot, target)
            }
        }
    resolved.chunked(NATIVE_ATTACHMENT_TARGET_LIMIT).forEach { chunk ->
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
            if (asset.reference != null && asset.verification != null) {
                available += entry.slot
            }
        }
    }
    return allSucceeded
}
