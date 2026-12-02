package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.MutableState
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.editorDigest
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.share.ShareStreamStaging
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

private const val DIGEST_BUFFER_BYTES = 8192

private data class ImportedMediaFingerprint(
    val sha256Hex: String,
    val bytes: Long,
)

/** Stores and exclusions used to match pre-upgrade imported share files against persisted native drafts. */
internal class LegacyImportedMediaLookup(
    val importedShareFiles: PrivateShareFiles,
    val editorSessions: EditorSessionStore,
    val editorSources: EditorSourceStore,
    val excludedIds: Set<String> = emptySet(),
)

/** Mutable composer shelf states owned by [ConversationScreen] for imported-share restore, intake, and exit. */
internal class ImportedShareComposerShelf(
    val mediaSlots: MutableState<List<PendingMediaSlot>>,
    val documentUris: MutableState<List<Uri>>,
    val documentDraftIds: MutableState<Map<String, String>>,
    val accountRef: String?,
    val groupIdHex: String,
) {
    /** Releases owned private-share items from the shelf, updates [mediaDraftState], and cleans leases and drafts. */
    fun exit(
        appState: WhiteNoiseAppState,
        importedShareFiles: PrivateShareFiles,
        importedShareAccount: String,
        mediaDraftState: ConversationMediaDraftState?,
    ) {
        val shareIdentity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value)
        val (exitingMedia, keptMedia) = mediaSlots.value.partition { importedShareFiles.owns(it.uri) }
        val (exitingDocs, keptDocs) = documentUris.value.partition(importedShareFiles::owns)
        val keptDocIds = documentDraftIds.value.filterKeys { key -> exitingDocs.none { it.toString() == key } }
        mediaSlots.value = keptMedia
        documentUris.value = keptDocs
        documentDraftIds.value = keptDocIds
        mediaDraftState?.updateInputs(keptMedia, keptDocs, accountRef, keptDocIds)
        val exiting = RestoredConversationAttachments(exitingMedia, exitingDocs)
        appState.releaseExitingImportedShares(importedShareFiles, importedShareAccount, shareIdentity, exiting)
    }

    /** Reconciles [staging] against live shelf state and any pre-upgrade native attachments. */
    suspend fun restore(
        appState: WhiteNoiseAppState,
        staging: ShareStreamStaging,
        importedShareFiles: PrivateShareFiles,
    ) {
        val legacyIds =
            appState.resolveLegacyImportedMediaIds(accountRef, groupIdHex, staging.mediaUris, importedShareFiles)
        val identity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value, legacyIds)
        val recovered =
            restoreImportedComposerAttachments(
                mediaSlots.value,
                documentUris.value,
                staging,
                importedShareFiles::owns,
                identity,
            )
        mediaSlots.value = recovered.mediaSlots
        documentUris.value = recovered.documentUris
    }

    /** Appends newly consumed inbound share streams without duplicating already-restored slots. */
    fun appendInbound(
        staged: ShareStreamStaging,
        maxItems: Int,
    ) {
        if (staged.mediaUris.isNotEmpty()) {
            val identity = ImportedShareIdentity(accountRef, groupIdHex, documentDraftIds.value)
            mediaSlots.value = identity.appendMediaSlots(mediaSlots.value, staged.mediaUris, maxItems)
        }
        if (staged.documentUris.isNotEmpty()) {
            documentUris.value = (documentUris.value + staged.documentUris).distinct()
        }
    }
}

/**
 * Matches pre-upgrade imported media URIs (staged before deterministic `"imported:<uri>"` IDs existed) back to
 * their persisted native attachment IDs using source-lease or inline plaintext digests, preserving edited bytes.
 */
internal suspend fun WhiteNoiseAppState.resolveLegacyImportedMediaIds(
    accountRef: String?,
    groupIdHex: String,
    uris: List<Uri>,
    importedShareFiles: PrivateShareFiles,
): Map<Uri, String> {
    val attachments =
        if (accountRef == null || uris.isEmpty()) {
            emptyList()
        } else {
            messageDraftRepository.draft(accountRef, groupIdHex).getOrNull()?.mediaAttachments.orEmpty()
        }
    return if (accountRef == null || attachments.isEmpty()) {
        emptyMap()
    } else {
        val lookup =
            LegacyImportedMediaLookup(
                importedShareFiles = importedShareFiles,
                editorSessions = editorSessionStore,
                editorSources = editorSourceStore,
                excludedIds = collectionOwnedDraftIds(accountRef, groupIdHex),
            )
        resolveLegacyImportedMediaIds(accountRef, groupIdHex, uris, attachments, lookup)
    }
}

/** Matches unmatched imported [uris] against pre-upgrade visual [attachments] via [lookup]. */
internal suspend fun resolveLegacyImportedMediaIds(
    accountRef: String,
    groupIdHex: String,
    uris: List<Uri>,
    attachments: List<MessageDraftAttachmentFfi>,
    lookup: LegacyImportedMediaLookup,
): Map<Uri, String> {
    if (uris.isEmpty() || attachments.isEmpty()) return emptyMap()
    val deterministicIds =
        uris.associateWith { uri -> stagedPhotoAttachmentId(accountRef, groupIdHex, "imported:$uri") }
    val existingIds = attachments.mapTo(HashSet()) { it.id }
    val unmatchedUris = uris.filter { uri -> deterministicIds.getValue(uri) !in existingIds }
    val excludedIds = deterministicIds.values.toSet() + lookup.excludedIds
    val legacyAttachments =
        if (unmatchedUris.isEmpty()) {
            emptyList()
        } else {
            attachments.filter { attachment ->
                attachment.isComposerVisual() && !attachment.isComposerDocument() && attachment.id !in excludedIds
            }
        }
    return if (legacyAttachments.isEmpty()) {
        emptyMap()
    } else {
        withContext(Dispatchers.IO) {
            val candidates = legacyVisualAttachmentDigests(accountRef, groupIdHex, legacyAttachments, lookup)
            matchLegacyImportedUris(unmatchedUris, lookup.importedShareFiles, candidates)
        }
    }
}

private fun legacyVisualAttachmentDigests(
    accountRef: String,
    groupIdHex: String,
    attachments: List<MessageDraftAttachmentFfi>,
    lookup: LegacyImportedMediaLookup,
): Map<ImportedMediaFingerprint, ArrayDeque<String>> {
    val byFingerprint = linkedMapOf<ImportedMediaFingerprint, ArrayDeque<String>>()
    attachments.forEach { attachment ->
        val lease =
            lookup.editorSessions
                .committed(accountRef, groupIdHex, attachment.id, attachment.editorDigest())
                ?.let { session -> lookup.editorSources.lease(session.sourceLeaseId) }
        val fingerprint =
            when {
                lease != null -> ImportedMediaFingerprint(lease.sha256Hex, lease.plaintextBytes.toLong())
                attachment.hasInlineBody() ->
                    ImportedMediaFingerprint(
                        MessageDigest
                            .getInstance("SHA-256")
                            .digest(attachment.plaintext)
                            .joinToString("") { "%02x".format(it) },
                        attachment.plaintext.size.toLong(),
                    )
                else -> null
            }
        if (fingerprint != null) {
            byFingerprint.getOrPut(fingerprint, ::ArrayDeque).addLast(attachment.id)
        }
    }
    return byFingerprint
}

private fun matchLegacyImportedUris(
    uris: List<Uri>,
    importedShareFiles: PrivateShareFiles,
    candidates: Map<ImportedMediaFingerprint, ArrayDeque<String>>,
): Map<Uri, String> {
    if (candidates.isEmpty()) return emptyMap()
    val matched = linkedMapOf<Uri, String>()
    for (uri in uris) {
        val fingerprint = importedShareFiles.resolve(uri)?.let(::fileFingerprint) ?: continue
        val attachmentId = candidates[fingerprint]?.removeFirstOrNull() ?: continue
        matched[uri] = attachmentId
    }
    return matched
}

private fun fileFingerprint(file: File): ImportedMediaFingerprint? =
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DIGEST_BUFFER_BYTES)
        var total = 0L
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                total += read
            }
        }
        ImportedMediaFingerprint(digest.digest().joinToString("") { "%02x".format(it) }, total)
    } catch (_: IOException) {
        null
    }
