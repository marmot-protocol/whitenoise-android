package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi

/** Seeds the confirmed own-send cache only while its account session is still active. */
internal suspend fun ConversationController.seedUploadedMediaCache(
    account: String,
    confirmedId: String,
    retained: RetainedMediaUpload,
    references: List<MediaAttachmentReferenceFfi>,
) {
    val bodyToken = retained.bodyPublicationToken ?: return
    // Seed the decrypted-bytes AND decoded-thumbnail caches under the
    // confirmed id so the sender's own bubble renders instantly — no
    // Blossom round-trip and no decode spinner. One cache entry per
    // attachment under `(account, messageId, attachmentIndex)`.
    //
    // Re-check the session/account immediately before seeding: the
    // upload + sendMediaAttachments above are long suspend points, and
    // a sign-out / account switch in that window runs
    // `clearInMemoryMediaCaches()` and bumps the upload-session epoch.
    // Without this guard, the in-memory L1 caches (which are NOT
    // generation-gated) would be repopulated with the just-signed-out
    // account's decrypted plaintext, surviving the sign-out clear until
    // the next `clearInMemoryMediaCaches()`. The L2 disk write below is
    // already generation-gated, but skipping it too on a stale session
    // keeps the behaviour consistent (it would no-op anyway). The bridge
    // insert below is intentionally left running: the publish already
    // committed, so the timeline state still needs reconciling.
    val sessionStillValid = mediaUploadSessionStillCurrent(account)
    if (confirmedId.isNotEmpty() && sessionStillValid) {
        retained.attachments.forEachIndexed { index, attachment ->
            if (!mediaUploadSessionStillCurrent(account)) return@forEachIndexed
            // MDK retains a file-backed item's own copy; only in-memory bytes seed the host cache.
            val bytes = attachment.inMemoryBytes ?: return@forEachIndexed
            val confirmedKey = mediaCacheKey(account, confirmedId, index)
            appState.cacheUploadedAttachment(
                confirmedKey,
                bytes,
                references.getOrNull(index)?.ciphertextSha256,
                bodyToken,
            )
            // Offload the multi-MB ARGB decode to Default; the
            // main-confined thumbnail-cache put resumes on Main.
            // Mirrors the receive/render path in WhiteNoiseApp.
            // The attachment names its sent draft's domain, the one its previews used.
            val decoded = mediaThumbnailDecoder(attachment, attachment.outgoingDomain)
            if (!mediaUploadSessionStillCurrent(account)) return@forEachIndexed
            if (decoded != null) {
                appState.cacheMediaThumbnail(confirmedKey, decoded, bodyToken = bodyToken)
            }
        }
    }
}

/**
 * Race-fix for own-sent media bubbles: seeds L1/L2 caches and rebinds any pending shared-media entries
 * onto [projectedMessageIdHex] when a pending optimistic reconciles against its confirmed projection.
 */
internal fun ConversationController.handoffOwnMediaCacheOnReconcile(
    optimisticKey: String,
    projectedMessageIdHex: String,
    projectedReferences: List<dev.ipf.marmotkit.MediaAttachmentReferenceFfi> = emptyList(),
) {
    val retained = retainedMediaUploads.get(optimisticKey)
    val boundRefs = projectedReferences.ifEmpty { retained?.uploadedReferences.orEmpty() }
    rebindPendingSharedMedia(optimisticKey.removePrefix("msg:"), projectedMessageIdHex, boundRefs)
    if (retained == null) return
    try {
        val bodyToken = retained.bodyPublicationToken
        val account = conversationAccountRef?.takeIf(::mediaUploadSessionStillCurrent)
        if (bodyToken != null && account != null) {
            // Seed every attachment under its own (messageId, attachmentIndex)
            // key so the projected album bubble's per-tile cache lookups all
            // hit immediately on reconcile.
            retained.attachments.forEachIndexed { index, attachment ->
                if (!mediaUploadSessionStillCurrent(account)) return@forEachIndexed
                // MDK retains a file-backed item's own copy; only in-memory bytes seed the host cache.
                val bytes = attachment.inMemoryBytes ?: return@forEachIndexed
                val cacheKey = mediaCacheKey(account, projectedMessageIdHex, index)
                appState.cacheUploadedAttachment(
                    cacheKey,
                    bytes,
                    retained.uploadedReferences?.getOrNull(index)?.ciphertextSha256,
                    bodyToken,
                )
                // Register local publication before yielding, including files beyond L1 admission,
                // so a confirmed card waits for its disk copy instead of re-downloading from Blossom.
                // Offload the multi-MB ARGB thumbnail decode off this main-thread
                // reconcile. The main-confined thumbnail-cache put resumes on Main
                // via launchMutation's Main.immediate scope. Mirrors the
                // receive/render path in WhiteNoiseApp.
                val posterSource = attachment
                appState.launchMutation {
                    val decoded = decodeMediaThumbnailOffMain(posterSource)
                    if (decoded != null && mediaUploadSessionStillCurrent(account)) {
                        appState.cacheMediaThumbnail(cacheKey, decoded, bodyToken = bodyToken)
                    }
                }
            }
        }
    } finally {
        if (retained.acceptedPending) {
            retainedMediaUploads.remove(optimisticKey)
            activeUploadKeys.remove(optimisticKey)
        }
    }
}
