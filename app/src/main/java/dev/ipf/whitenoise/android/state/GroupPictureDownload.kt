package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.withholdsPictures

/** The current MDK row, or null if membership is unknown or the chat withholds pictures. */
internal suspend fun WhiteNoiseAppState.pictureRow(
    account: String,
    groupId: String,
): ChatListRowFfi? {
    val row =
        runCatchingCancellable {
            marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(account, groupId) }
        }.getOrNull()
    return row?.takeUnless { it.withholdsPictures }
}

/**
 * The first caller supplies the download for everyone sharing an encrypted avatar. After transfer admission,
 * check MDK even if the screen that queued it has closed and no chat list is watching the group. Recheck the
 * runtime and the callers' permissions after the row read, immediately before contacting the host.
 */
internal suspend fun WhiteNoiseAppState.downloadGroupPicture(
    account: String,
    groupId: String,
    mayStart: () -> Boolean,
): ByteArray? =
    marmotTransfer {
        if (pictureRow(account, groupId) == null || marmotOrNull() !== this) return@marmotTransfer null
        if (mayStart()) downloadGroupBlossomImage(account, groupId) else null
    }
