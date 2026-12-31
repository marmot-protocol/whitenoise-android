package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.core.IndexedAttachment

internal fun ttsBodyIsCollapsed(
    collapseEnabled: Boolean,
    measuredBodyHeightPx: Int?,
    maxBodyHeightPx: Int,
): Boolean = collapseEnabled && (measuredBodyHeightPx == null || measuredBodyHeightPx > maxBodyHeightPx)

/**
 * Selects the final file card as the message footer owner when there is no caption.
 * A caption is the message's last line and carries the footer itself.
 * Confirmed and optimistic file renderers apply the returned ownership only to their last card.
 */
internal fun fileCardOwnsFooter(
    deleted: Boolean,
    fileCount: Int,
    hasCaption: Boolean = false,
): Boolean = !deleted && fileCount > 0 && !hasCaption

/** Gives the final received recording the available footer when all attachments are accepted. */
internal fun BubbleMedia.transcriptFooterVoice(
    showReceivedVoice: Boolean,
    footerAvailable: Boolean,
): IndexedAttachment? = audio.lastOrNull()?.takeIf { showReceivedVoice && footerAvailable && rejected.isEmpty() }

/** True when one file is all there is above the message's text, so its card may fill the bubble. */
internal val BubbleMedia.isOneFile: Boolean
    get() = files.size == 1 && visuals.isEmpty() && audio.isEmpty() && rejected.isEmpty()
