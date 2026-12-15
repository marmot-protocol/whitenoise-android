package dev.ipf.whitenoise.android.share

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.notifications.NotificationPreviewToken
import dev.ipf.whitenoise.android.notifications.PictureIdentity
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_TAG_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.nativeFileBackedSendLimits
import java.lang.ref.WeakReference

private const val BASE_SHARE_IMPORT_TIMEOUT_MS = 60_000L

/** Android intake bounds; file transport uses the sender contract while image decoding remains separately bounded. */
internal data class ShareImportLimits(
    val imageBytes: Long,
    val documentBytes: Long,
    val batchCiphertextBytes: Long,
) {
    init {
        require(imageBytes >= 0 && documentBytes >= 0 && batchCiphertextBytes >= 0)
    }

    /** Every retained item reserves the same tag overhead that the file-backed sender charges. */
    fun remainingPlaintext(usedCiphertextBytes: Long): Long {
        val remaining = batchCiphertextBytes - usedCiphertextBytes - FILE_BACKED_TAG_BYTES
        return remaining.coerceAtLeast(0L)
    }

    /** Scales the finite batch deadline with trusted byte allowance, preserving the legacy throughput budget. */
    fun importTimeoutMs(): Long {
        val windows = 1L + (batchCiphertextBytes - 1L).coerceAtLeast(0L) / PRIVATE_SHARE_BATCH_MAX_BYTES
        return BASE_SHARE_IMPORT_TIMEOUT_MS * windows
    }

    /** Private originals are bounded independently of available filesystem space. */
    val storageBytes: Long get() = batchCiphertextBytes

    /** Restored originals obey the same MIME-specific boundary as new imports. */
    fun fileBytes(mime: String): Long = if (mime.startsWith("image/")) imageBytes else documentBytes
}

/** Native-unavailable intake stays compatible with the existing memory-backed sender. */
internal val LEGACY_SHARE_IMPORT_LIMITS =
    ShareImportLimits(PRIVATE_SHARE_MAX_BYTES, PRIVATE_SHARE_DOCUMENT_MAX_BYTES, PRIVATE_SHARE_BATCH_MAX_BYTES)

/** Converts only the existing platform sender contract; this does not define native upload or decoder policy. */
internal fun shareImportLimits(limits: FileBackedSendLimits?): ShareImportLimits {
    if (limits == null) return LEGACY_SHARE_IMPORT_LIMITS
    val document = minOf(limits.perFileBytes, (limits.batchCiphertextBytes - FILE_BACKED_TAG_BYTES).coerceAtLeast(0L))
    return ShareImportLimits(
        imageBytes = minOf(PRIVATE_SHARE_MAX_BYTES, document),
        documentBytes = document,
        batchCiphertextBytes = limits.batchCiphertextBytes,
    )
}

/** Called lazily on intake/provider I/O, never while creating a composition's ownership checker. */
internal fun nativeShareImportLimits(): ShareImportLimits = shareImportLimits(nativeFileBackedSendLimits())

/**
 * Everything in memory that decides what a Direct Share publication contains, gathered without any system-service
 * call, bitmap render or lock, so an unchanged chat list can be recognised before the publisher does any of them.
 * [inFlightRevision] changes whenever a card holds, releases or replaces the shortcut a publication retains for it.
 * Pictures are held by weak identity only, as in a shortcut fingerprint.
 */
internal data class ShareInputSignature(
    val accountRef: String,
    val previewToken: NotificationPreviewToken,
    val targets: List<ShareTargetInput>,
    val inFlightRevision: Long = 0L,
)

/** One ranked target's inputs, including the contact and group-picture ownership that stamp its icon. */
internal data class ShareTargetInput(
    val groupIdHex: String,
    val title: String,
    val avatarUrl: String?,
    val localContactAvatar: Boolean,
    val picture: PictureIdentity,
    val peer: String?,
    val groupOwnsPicture: Boolean,
)

internal fun shareInputSignature(
    accountRef: String,
    previewToken: NotificationPreviewToken,
    candidates: List<ShareShortcutTarget>,
    chatsByGroup: Map<String, ChatListItem>,
    inFlightRevision: Long = 0L,
): ShareInputSignature =
    ShareInputSignature(
        accountRef = accountRef,
        previewToken = previewToken,
        inFlightRevision = inFlightRevision,
        targets =
            candidates.map { target ->
                val item = chatsByGroup[target.groupIdHex]
                val picture = target.avatarBitmap ?: AvatarImageLoader.peekBitmap(target.avatarUrl)
                ShareTargetInput(
                    groupIdHex = target.groupIdHex,
                    title = target.title,
                    avatarUrl = target.avatarUrl,
                    localContactAvatar = target.localContactAvatar,
                    picture = PictureIdentity(picture?.let { WeakReference<Any>(it) }),
                    peer = item?.avatarAccount,
                    groupOwnsPicture = item?.let(GroupProjector::ownsGroupPicture) ?: false,
                )
            },
    )
