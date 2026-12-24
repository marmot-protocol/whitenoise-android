package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Whether the conversation for [accountRef] and [groupIdHex] withholds rows behind a hide list that is not coming back
 * on its own: its key is lost, or a whole round of rereads failed. A shorter outage stays quiet, as it heals itself.
 */
internal fun WhiteNoiseAppState.hiddenMessageStoreNeedsAttention(
    accountRef: String?,
    groupIdHex: String,
): Boolean = hiddenMessageStoreRecovery().needsAttention.value && isTimelineWithheld(accountRef, groupIdHex)

/** Whether the last timeline publication of this conversation withheld rows because the hide list was unreadable. */
internal fun WhiteNoiseAppState.isTimelineWithheld(
    accountRef: String?,
    groupIdHex: String,
): Boolean {
    val withheld = hiddenMessageStoreRecovery().withheldTimelines.value
    return withheld.isNotEmpty() && MessageHidePreferences.preferenceKey(accountRef, groupIdHex) in withheld
}

/** Records on each timeline publication whether it was [withheld], writing state only when that changes. */
internal fun WhiteNoiseAppState.noteTimelineWithheld(
    accountRef: String?,
    groupIdHex: String,
    withheld: Boolean,
) {
    val timelines = hiddenMessageStoreRecovery().withheldTimelines
    if (!withheld && timelines.value.isEmpty()) return
    val key = MessageHidePreferences.preferenceKey(accountRef, groupIdHex) ?: return
    if (withheld == key in timelines.value) return
    timelines.value = if (withheld) timelines.value + key else timelines.value - key
}

/**
 * Discards an unreadable hide list at the person's request, so the withheld content of every conversation and profile
 * comes back, the messages they had hidden included. A list that opens after all is kept and applied instead.
 * Returns whether the store is usable again.
 */
internal suspend fun WhiteNoiseAppState.clearUnreadableHiddenMessageStore(): Boolean =
    withContext(NonCancellable) {
        val usable =
            hiddenMessageMutationMutex.withLock {
                withContext(Dispatchers.IO) { hiddenMessagesStore.discardUnreadable() }
            }
        usable && rereadPending(hiddenMessageStoreRecovery()) == null
    }

/** Whether this conversation withholds rows behind a hide list that could not be read. */
internal val ConversationController.isWithheld: Boolean
    get() = appState.isTimelineWithheld(conversationAccountRef, group.groupIdHex)
