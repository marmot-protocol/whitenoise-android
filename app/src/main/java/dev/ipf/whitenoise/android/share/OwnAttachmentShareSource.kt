package dev.ipf.whitenoise.android.share

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.AttachmentHandoffProvider
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.HandedOutAttachment
import dev.ipf.whitenoise.android.media.HandoffProviderLookup
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.media.isSharedPlaintextWipePending
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Admits a chat attachment that White Noise handed to another app and that app now shares back, such as a PDF opened
 * from a chat in an external viewer. The viewer forwards our own provider URI, which the importer otherwise rejects.
 *
 * Trust rests on the URI itself: both kinds name an unguessable token or file that only a recipient of the attachment
 * knows, and that app could already read the same bytes. A URI therefore works more than once, so one file can go to
 * several chats. It stops working when the attachment does: message removal, account wipe and eviction drop the
 * handoff entry or the copy, switching accounts drops the previous account's handoffs, and a restart drops both kinds.
 * While a deleted message still waits for its cleanup, nothing is admitted. Every other URI on our providers stays
 * rejected.
 */
internal fun ownAttachmentShareSource(
    context: Context,
    uri: Uri,
): TrustedShareSource? {
    val attachment = admittedAttachment(context, uri) ?: return null
    return TrustedShareSource(
        name = attachment.name,
        mime = attachment.mime,
        size = attachment.size,
        sha256 = null,
        open = { Files.newInputStream(attachment.file.toPath(), LinkOption.NOFOLLOW_LINKS) },
        stillAdmitted = { admittedAttachment(context, uri) != null },
    )
}

private fun admittedAttachment(
    context: Context,
    uri: Uri,
): HandedOutAttachment? {
    if (DeletedMessageCleanups.isPending) return null
    // A lookup that fails refuses this attachment only, so the other files shared with it still arrive.
    val attachment = runCatching { liveHandoff(context, uri) ?: liveSharedCopy(context, uri) }.getOrNull()
    return attachment?.takeIf {
        Files.isRegularFile(it.file.toPath(), LinkOption.NOFOLLOW_LINKS) && it.file.length() == it.size
    }
}

/** Resolves a live MDK handoff through the same checks its provider applies before serving it. */
private fun liveHandoff(
    context: Context,
    uri: Uri,
): HandedOutAttachment? {
    val lookup =
        AttachmentHandoffProvider.registryOverride.resolveForProvider(
            attachmentHandoffAuthority(context),
            uri,
            AttachmentHandoffProvider.allowedRootOverride ?: attachmentHandoffAccountsRoot(context),
        )
    val entry = (lookup as? HandoffProviderLookup.Valid)?.entry ?: return null
    // A wipe keeps its record until its handoffs have ended, so an account being removed serves nothing here either.
    if (isSharedPlaintextWipePending(context, sharedPlaintextPrefix(context, entry.accountRef))) return null
    return HandedOutAttachment(entry.canonicalFile, entry.displayName, entry.verifiedMime, entry.byteCount)
        .takeIf { uri == entry.uri }
}

/** Resolves a FileProvider attachment copy, used when MDK held no body to hand off, such as a file still sending. */
private fun liveSharedCopy(
    context: Context,
    uri: Uri,
): HandedOutAttachment? =
    SharedAttachmentLinks.find(uri)?.takeUnless {
        // The wipe record is cleared only after its files are deleted, so read it before looking for the file.
        isSharedPlaintextWipePending(context, it.file.name) || AttachmentPlaintextCache.isRetired(it.file)
    }
