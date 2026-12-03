package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.ShareStreamStaging
import dev.ipf.whitenoise.android.state.ATTACHMENT_COLLECTION_MAX_ITEMS
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.appendPendingMediaSlots
import dev.ipf.whitenoise.android.ui.conversation.media.newPendingMediaSlot

/** Appends imported media URIs without duplicating slots already present by URI or deterministic ID. */
internal fun appendUniqueImportedMediaSlots(
    current: List<PendingMediaSlot>,
    uris: List<Uri>,
    maxItems: Int,
    identity: ImportedShareIdentity? = null,
): List<PendingMediaSlot> {
    val existingIds = current.mapTo(HashSet(), PendingMediaSlot::id)
    val existingUris = current.mapTo(HashSet(), PendingMediaSlot::uri)
    val added =
        uris.filterNot { uri ->
            uri in existingUris || identity?.mediaSlotId(uri)?.let { it in existingIds } == true
        }
    val createSlot = identity?.let { owner -> owner::mediaSlot } ?: ::newPendingMediaSlot
    return appendPendingMediaSlots(current, added, maxItems, createSlot)
}

/** Restores imported ordering while preserving edited occurrence identities and ordinary picker positions. */
internal fun restoreImportedMediaSlots(
    current: List<PendingMediaSlot>,
    restored: List<Uri>,
    maxItems: Int,
    owns: (Uri) -> Boolean,
    identity: ImportedShareIdentity? = null,
): List<PendingMediaSlot> {
    val restoredById =
        if (identity == null) {
            emptyMap()
        } else {
            restored.mapNotNull { uri -> identity.mediaSlotId(uri)?.let { it to uri } }.toMap()
        }
    val ownedUris = current.filter { owns(it.uri) }.mapTo(HashSet(), PendingMediaSlot::uri)
    val retained =
        current.mapNotNull { slot ->
            when {
                !owns(slot.uri) -> {
                    val rebound = restoredById[slot.id]?.takeUnless { it in ownedUris }
                    if (rebound != null) slot.copy(uri = rebound) else slot
                }
                slot.uri in restored -> slot
                else -> null
            }
        }
    val appended = appendUniqueImportedMediaSlots(retained, restored, maxItems, identity)
    val importedInOrder = appended.filter { owns(it.uri) }.sortedBy { restored.indexOf(it.uri) }.iterator()
    return appended.map { slot -> if (owns(slot.uri)) importedInOrder.next() else slot }
}

/** Recover accepted sources without discarding bytes or changing an existing edited occurrence. */
internal fun restoreImportedComposerAttachments(
    currentMedia: List<PendingMediaSlot>,
    currentDocuments: List<Uri>,
    staging: ShareStreamStaging,
    owns: (Uri) -> Boolean,
    identity: ImportedShareIdentity? = null,
): RestoredConversationAttachments {
    val allRestored = (staging.mediaUris + staging.documentUris).distinct()
    val allRestoredSet = allRestored.toSet()
    val existingMedia = currentMedia.filter { owns(it.uri) && it.uri in allRestoredSet }.map { it.uri }
    val existingDocuments = currentDocuments.filter { owns(it) && it in allRestoredSet }
    val ownedSet = (existingMedia + existingDocuments).toSet()
    val (reboundToMedia, reboundDocsByNative) =
        reboundImportedNativeEntries(
            currentMedia,
            currentDocuments,
            allRestored.filterNot(ownedSet::contains),
            owns,
            identity,
        )
    val mediaExcluded = (existingDocuments + reboundDocsByNative.values).toSet()
    val documentExcluded = (existingMedia + reboundToMedia).toSet()
    val media = (staging.mediaUris.filterNot(mediaExcluded::contains) + existingMedia + reboundToMedia).distinct()
    val documents =
        (staging.documentUris.filterNot(documentExcluded::contains) + existingDocuments + reboundDocsByNative.values)
            .distinct()
    val retainedDocuments = currentDocuments.filterNot(owns).map { uri -> reboundDocsByNative[uri] ?: uri }
    val addedDocuments = documents.filterNot(retainedDocuments::contains)
    return RestoredConversationAttachments(
        restoreImportedMediaSlots(currentMedia, media, Int.MAX_VALUE, owns, identity),
        (retainedDocuments + addedDocuments).distinct(),
    )
}

private fun reboundImportedNativeEntries(
    currentMedia: List<PendingMediaSlot>,
    currentDocuments: List<Uri>,
    unbound: List<Uri>,
    owns: (Uri) -> Boolean,
    identity: ImportedShareIdentity?,
): Pair<Set<Uri>, Map<Uri, Uri>> {
    if (identity == null || unbound.isEmpty()) return emptySet<Uri>() to emptyMap()
    val restoredMediaById =
        buildMap {
            for (uri in unbound) {
                val id = identity.mediaSlotId(uri)
                if (id != null) put(id, uri)
            }
        }
    val restoredDocById =
        buildMap {
            for (uri in unbound) {
                val id = identity.documentAttachmentId(uri)
                if (id != null) put(id, uri)
            }
        }
    val reboundToMedia =
        currentMedia.filterNot { owns(it.uri) }.mapNotNull { slot -> restoredMediaById[slot.id] }.toSet()
    val reboundDocs =
        buildMap {
            for (uri in currentDocuments) {
                val nativeId = if (owns(uri)) null else identity.documentDraftIds[uri.toString()]
                val matched = if (nativeId == null) null else restoredDocById[nativeId]
                if (matched != null && matched !in reboundToMedia) put(uri, matched)
            }
        }
    return reboundToMedia to reboundDocs
}

/** An over-limit recovery requires explicit removal; it must never silently drop a saved source. */
internal fun importedComposerExceedsLimit(
    media: List<PendingMediaSlot>,
    documents: List<Uri>,
    maxItems: Int,
    owns: (Uri) -> Boolean,
): Boolean {
    if (media.size + documents.size <= maxItems) return false
    return media.any { owns(it.uri) } || documents.any(owns)
}

/** The leading part of a pick that fits the composer's combined limit, and how many items did not fit. */
internal data class ComposerAttachmentAdmission<T>(
    val accepted: List<T>,
    val droppedCount: Int,
)

/**
 * Keeps the first [added] items, in order, that fit beside [mediaCount] staged media and [documentCount]
 * staged documents under one combined [maxItems] limit (#2576). Already staged items are never trimmed,
 * even when a recovered shelf is over the limit, and every item that does not fit is counted.
 */
internal fun <T> admitComposerAttachments(
    added: List<T>,
    mediaCount: Int,
    documentCount: Int,
    maxItems: Int,
): ComposerAttachmentAdmission<T> {
    val accepted = added.take((maxItems - mediaCount - documentCount).coerceAtLeast(0))
    return ComposerAttachmentAdmission(accepted, added.size - accepted.size)
}

/**
 * Tells the user how many of [offeredCount] picks were added, how many did not fit and what the combined
 * [limit] is, so no path drops a pick without saying so (#2576). [detail] carries a second outcome of the
 * same pick, such as an unreadable image, in the same notice instead of a later notice replacing this one.
 * [unreadableCount] admitted picks that could not be read are not counted as added, nor as over the limit.
 */
internal fun WhiteNoiseAppState.presentAttachmentAdmission(
    context: Context,
    acceptedCount: Int,
    offeredCount: Int,
    limit: Int = ATTACHMENT_COLLECTION_MAX_ITEMS,
    detail: AppText? = null,
    unreadableCount: Int = 0,
) {
    val rejected = offeredCount - acceptedCount
    if (rejected <= 0) return
    presentText(
        AppText.Plain(
            context.resources.getQuantityString(
                R.plurals.attachment_collection_limit_result,
                rejected,
                acceptedCount - unreadableCount,
                offeredCount,
                rejected,
                limit,
            ),
        ),
        detail = detail,
    )
}

/** The admission's accepted, rejected and limit counts as one notice; nothing is shown when all fit. */
internal fun <T> WhiteNoiseAppState.presentAdmission(
    context: Context,
    admission: ComposerAttachmentAdmission<T>,
    detail: AppText? = null,
    unreadableCount: Int = 0,
) = presentAttachmentAdmission(
    context,
    admission.accepted.size,
    admission.accepted.size + admission.droppedCount,
    detail = detail,
    unreadableCount = unreadableCount,
)

/**
 * How many items one system photo-picker result may hold: the combined limit, lowered to what the platform
 * picker accepts where it reports a smaller maximum. Over-limit results are still admitted and reported.
 */
@android.annotation.SuppressLint("NewApi") // getPickImagesMaxLimit is guarded by the SDK and extension checks.
internal fun photoPickerItemLimit(): Int {
    val platformPicker =
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU ||
            (
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                    android.os.ext.SdkExtensions
                        .getExtensionVersion(android.os.Build.VERSION_CODES.R) >= 2
            )
    val platformLimit = if (platformPicker) android.provider.MediaStore.getPickImagesMaxLimit() else Int.MAX_VALUE
    return platformLimit.coerceIn(2, ATTACHMENT_COLLECTION_MAX_ITEMS)
}

/** Adds missing native items without discarding later picks, current occurrence URIs or private ownership. */
internal fun mergeRestoredComposerAttachments(
    currentMedia: List<PendingMediaSlot>,
    currentDocuments: List<Uri>,
    restored: RestoredConversationAttachments,
    owns: (Uri) -> Boolean,
): RestoredConversationAttachments {
    val currentIds = currentMedia.map(PendingMediaSlot::id).toSet()
    val missingNative = restored.mediaSlots.filter { !owns(it.uri) && it.id !in currentIds }
    return RestoredConversationAttachments(
        mediaSlots = missingNative + currentMedia,
        documentUris = (restored.documentUris.filterNot(owns) + currentDocuments).distinct(),
    )
}

/**
 * A restored composer shelf: its media slots and document URIs, and each document whose old shelf URI the restore
 * moved to an app-owned copy, old URI to copy, so a merge can apply the move where the document stands.
 */
internal data class RestoredConversationAttachments(
    val mediaSlots: List<PendingMediaSlot>,
    val documentUris: List<Uri>,
    val relinkedDocuments: Map<Uri, Uri> = emptyMap(),
)

/**
 * Apply authoritative ordinary reconciliation while retaining independent imported picks in place. A slot or document
 * the reconciliation relinked to an app-owned copy takes the copy's URI where it stands on the shelf.
 */
internal fun mergeReconciledComposerAttachments(
    currentMedia: List<PendingMediaSlot>,
    currentDocuments: List<Uri>,
    reconciled: RestoredConversationAttachments,
    owns: (Uri) -> Boolean,
): RestoredConversationAttachments {
    val reconciledSlots = reconciled.mediaSlots.associateBy(PendingMediaSlot::id)
    val retainedMedia = currentMedia.mapNotNull { if (owns(it.uri)) it else reconciledSlots[it.id] }
    val retainedDocuments =
        currentDocuments.mapNotNull { uri ->
            if (owns(uri)) uri else (reconciled.relinkedDocuments[uri] ?: uri).takeIf { it in reconciled.documentUris }
        }
    val currentIds = retainedMedia.map(PendingMediaSlot::id).toSet()
    return RestoredConversationAttachments(
        reconciled.mediaSlots.filter { !owns(it.uri) && it.id !in currentIds } + retainedMedia,
        reconciled.documentUris.filter { !owns(it) && it !in retainedDocuments } + retainedDocuments,
    )
}
