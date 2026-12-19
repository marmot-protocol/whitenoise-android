@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.forwardMediaNeedsLocalBytes

/** Identifies one attachment slot on a conversation message for batched local-availability probing. */
internal data class ForwardLocalAttachmentSlot(
    val messageIdHex: String,
    val attachmentIndex: Int,
)

/** Resolved native target paired with its originating forward slot for one batched FFI query. */
private data class ResolvedForwardNativeSlot(
    val slot: ForwardLocalAttachmentSlot,
    val target: NativeAttachmentTarget,
)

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
): Set<Int> {
    if (candidateIndices.isEmpty()) return emptySet()
    val slots = candidateIndices.distinct().map { ForwardLocalAttachmentSlot(messageIdHex, it) }
    return resolveLocalForwardAttachmentSlots(slots).mapTo(mutableSetOf()) { it.attachmentIndex }
}

/**
 * Resolves local forward availability across [slots] in one off-main pass: checks host memory and disk caches first,
 * then batches any remaining slots through `attachmentLocalAssets` in chunks of [NATIVE_ATTACHMENT_TARGET_LIMIT].
 * Never triggers network acquisition or returns plaintext bytes to Kotlin, and discards late results after an
 * account or runtime change.
 */
@Suppress("MaxLineLength") // Single-parameter signature kept on one line by ktlint.
internal suspend fun ConversationController.resolveLocalForwardAttachmentSlots(slots: List<ForwardLocalAttachmentSlot>): Set<ForwardLocalAttachmentSlot> {
    val account = boundAccountRef
    if (slots.isEmpty() || account == null || appState.activeAccountRef != account) return emptySet()
    val generation = appState.runtimeGeneration
    val groupIdHex = group.groupIdHex
    val uniqueSlots = slots.distinct()
    val available =
        uniqueSlots.filterTo(mutableSetOf()) { slot ->
            hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
        }
    val missingAfterSync = uniqueSlots.filterNot(available::contains)
    if (missingAfterSync.isNotEmpty()) {
        val stillMissing = probeHydratedHostSlots(account, groupIdHex, missingAfterSync, available)
        if (stillMissing.isNotEmpty() && ownsForwardProbe(account, generation, groupIdHex)) {
            probeNativeRetainedSlots(account, generation, groupIdHex, stillMissing, available)
        }
    }
    return if (ownsForwardProbe(account, generation, groupIdHex)) available else emptySet()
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
 * path just like locator-backed attachments.
 */
private suspend fun ConversationController.probeNativeRetainedSlots(
    account: String,
    generation: Int,
    groupIdHex: String,
    slots: List<ForwardLocalAttachmentSlot>,
    available: MutableSet<ForwardLocalAttachmentSlot>,
) {
    val resolved =
        slots.mapNotNull { slot ->
            if (!ownsForwardProbe(account, generation, groupIdHex)) return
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
                    ?: return@mapNotNull null
            ResolvedForwardNativeSlot(slot, target)
        }
    resolved.chunked(NATIVE_ATTACHMENT_TARGET_LIMIT).forEach { chunk ->
        if (!ownsForwardProbe(account, generation, groupIdHex)) return
        val assets =
            runCatchingCancellable {
                appState.marmotIo {
                    attachmentLocalAssets(account, groupIdHex, chunk.map { it.target.toFfi() })
                }
            }.getOrNull() ?: return@forEach
        if (assets.size != chunk.size) return@forEach
        chunk.forEachIndexed { index, entry ->
            val asset = assets[index]
            if (asset.reference != null && asset.verification != null) {
                available += entry.slot
            }
        }
    }
}
